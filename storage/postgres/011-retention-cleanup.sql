-- Original GoreeCloud MIT source. Transactional migration after 001-009.
-- Number 010 is reserved for device endpoints; this migration does not depend on it.
-- Enforces the founder-approved retention periods when an operator chooses to run it. This
-- file deletes nothing, and nothing calls the new function by itself.
BEGIN;
-- Finished rows had no finish time. Rows already finished start counting from this migration,
-- so none can be removed earlier than its full period from now.
ALTER TABLE notify.outbox ADD COLUMN finished_at timestamptz;
UPDATE notify.outbox SET finished_at=clock_timestamp() WHERE state IN ('dispatched','expired','dead');
ALTER TABLE notify.outbox ADD CONSTRAINT outbox_finished_at
 CHECK((state IN ('dispatched','expired','dead'))=(finished_at IS NOT NULL));
CREATE INDEX outbox_finished ON notify.outbox(tenant,finished_at) WHERE finished_at IS NOT NULL;
-- One place for every path that ends a delivery, including future ones.
CREATE FUNCTION notify.record_finish() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 NEW.finished_at:=CASE WHEN NEW.state IN ('dispatched','expired','dead') THEN clock_timestamp() END;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION notify.record_finish() FROM PUBLIC;
CREATE TRIGGER outbox_finish BEFORE UPDATE ON notify.outbox FOR EACH ROW
 WHEN (OLD.state IS DISTINCT FROM NEW.state) EXECUTE FUNCTION notify.record_finish();

-- Delivering notifications does not imply authority to remove records.
ALTER TABLE notify_access.worker_grant ADD COLUMN purge boolean NOT NULL DEFAULT false;
CREATE INDEX delivery_consent_history_key ON notify_access.delivery_consent_history(tenant,recipient,publisher,topic,change_id);
CREATE INDEX delivery_consent_history_age ON notify_access.delivery_consent_history(tenant,changed_at);
CREATE INDEX deleted_event_age ON notify.deleted_event(tenant,deleted_at);
GRANT DELETE ON notify.deleted_event,notify_access.delivery_consent_history TO notify_access_owner;
GRANT SELECT ON notify_access.delivery_consent_history TO notify_access_owner;

-- The periods are fixed here on purpose: a caller cannot pass a wrong number and lose records.
-- Changing one needs a reviewed migration. Inbox events are never touched.
-- With p_apply false it only counts everything that is due. With p_apply true it removes at most
-- p_limit rows of each kind and returns what it removed; repeat until every count is below p_limit.
CREATE FUNCTION notify_access.purge_records(p_tenant uuid,p_limit integer,p_apply boolean)
RETURNS TABLE(delivered bigint,expired bigint,failed bigint,consent_history bigint,deletion_records bigint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE
 at timestamptz:=clock_timestamp();
 short_cut timestamptz:=at-interval '30 days';
 long_cut timestamptz:=at-interval '90 days';
 history_cut timestamptz:=at-interval '2 years';
BEGIN
 IF p_tenant IS NULL OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 1000 OR p_apply IS NULL
 THEN RAISE EXCEPTION 'invalid cleanup request' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active AND g.purge FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'cleanup denied' USING ERRCODE='42501'; END IF;
 IF NOT p_apply THEN
  RETURN QUERY SELECT
   (SELECT count(*) FROM notify.outbox o WHERE o.tenant=p_tenant AND o.state='dispatched' AND o.finished_at<short_cut),
   (SELECT count(*) FROM notify.outbox o WHERE o.tenant=p_tenant AND o.state='expired' AND o.finished_at<short_cut),
   (SELECT count(*) FROM notify.outbox o WHERE o.tenant=p_tenant AND o.state='dead' AND o.finished_at<long_cut),
   (SELECT count(*) FROM notify_access.delivery_consent_history h WHERE h.tenant=p_tenant AND h.changed_at<history_cut
     AND EXISTS (SELECT 1 FROM notify_access.delivery_consent_history n WHERE (n.tenant,n.recipient,n.publisher,n.topic)=(h.tenant,h.recipient,h.publisher,h.topic) AND n.change_id>h.change_id)),
   (SELECT count(*) FROM notify.deleted_event d WHERE d.tenant=p_tenant AND d.deleted_at<long_cut);
  RETURN;
 END IF;
 -- One cleanup per tenant at a time. Delivery, publishing and deletion do not take this lock.
 PERFORM pg_advisory_xact_lock(hashtextextended('notify.purge:'||p_tenant::text,0));
 WITH due AS (
  SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o WHERE o.tenant=p_tenant AND o.state='dispatched' AND o.finished_at<short_cut
  ORDER BY o.finished_at LIMIT p_limit FOR UPDATE SKIP LOCKED)
 DELETE FROM notify.outbox o USING due d WHERE (o.tenant,o.recipient,o.event_id)=(d.tenant,d.recipient,d.event_id);
 GET DIAGNOSTICS delivered=ROW_COUNT;
 WITH due AS (
  SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o WHERE o.tenant=p_tenant AND o.state='expired' AND o.finished_at<short_cut
  ORDER BY o.finished_at LIMIT p_limit FOR UPDATE SKIP LOCKED)
 DELETE FROM notify.outbox o USING due d WHERE (o.tenant,o.recipient,o.event_id)=(d.tenant,d.recipient,d.event_id);
 GET DIAGNOSTICS expired=ROW_COUNT;
 WITH due AS (
  SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o WHERE o.tenant=p_tenant AND o.state='dead' AND o.finished_at<long_cut
  ORDER BY o.finished_at LIMIT p_limit FOR UPDATE SKIP LOCKED)
 DELETE FROM notify.outbox o USING due d WHERE (o.tenant,o.recipient,o.event_id)=(d.tenant,d.recipient,d.event_id);
 GET DIAGNOSTICS failed=ROW_COUNT;
 -- The latest entry for each publisher and topic stays, however old: it explains current consent.
 WITH due AS (
  SELECT h.change_id FROM notify_access.delivery_consent_history h WHERE h.tenant=p_tenant AND h.changed_at<history_cut
  AND EXISTS (SELECT 1 FROM notify_access.delivery_consent_history n WHERE (n.tenant,n.recipient,n.publisher,n.topic)=(h.tenant,h.recipient,h.publisher,h.topic) AND n.change_id>h.change_id)
  ORDER BY h.changed_at LIMIT p_limit)
 DELETE FROM notify_access.delivery_consent_history h USING due d WHERE h.change_id=d.change_id;
 GET DIAGNOSTICS consent_history=ROW_COUNT;
 WITH due AS (
  SELECT d.tenant,d.recipient,d.publisher,d.key_hash FROM notify.deleted_event d WHERE d.tenant=p_tenant AND d.deleted_at<long_cut
  ORDER BY d.deleted_at LIMIT p_limit)
 DELETE FROM notify.deleted_event e USING due d WHERE (e.tenant,e.recipient,e.publisher,e.key_hash)=(d.tenant,d.recipient,d.publisher,d.key_hash);
 GET DIAGNOSTICS deletion_records=ROW_COUNT;
 RETURN NEXT;
END $$;
ALTER FUNCTION notify_access.purge_records(uuid,integer,boolean) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.purge_records(uuid,integer,boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.purge_records(uuid,integer,boolean) TO notify_worker;
COMMIT;
