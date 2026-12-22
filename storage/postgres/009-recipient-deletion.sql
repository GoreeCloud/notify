-- Original GoreeCloud MIT source. Transactional migration after 001-006 and 008.
-- Lets an authorized recipient session permanently delete its own notifications.
-- No existing event, outbox or consent row is changed, and nothing is deleted by this file.
BEGIN;
-- Reading an inbox does not imply authority to delete from it.
ALTER TABLE notify_access.read_grant ADD COLUMN delete_events boolean NOT NULL DEFAULT false;

-- A publisher that retries a request must not bring a deleted notification back. Keep only
-- what recognises the retry: no topic, no content, and a hash instead of the publisher's key.
CREATE TABLE notify.deleted_event (
 tenant uuid NOT NULL, recipient uuid NOT NULL, publisher uuid NOT NULL,
 key_hash bytea NOT NULL CHECK(octet_length(key_hash)=32),
 event_id uuid NOT NULL, seq bigint NOT NULL,
 deleted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant,recipient,publisher,key_hash)
);
REVOKE ALL ON notify.deleted_event FROM PUBLIC;
GRANT SELECT,INSERT ON notify.deleted_event TO notify_access_owner;
GRANT DELETE ON notify.event,notify.outbox TO notify_access_owner;

-- Same contract as 001, plus the check for a deleted original. The publisher sees an ordinary
-- repeat, so it does not learn that the recipient deleted anything.
CREATE OR REPLACE FUNCTION notify.publish(p_tenant uuid,p_recipient uuid,p_publisher uuid,p_key text,p_topic text,p_payload jsonb)
RETURNS TABLE(event_id uuid,seq bigint,created boolean)
LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
DECLARE old notify.event%ROWTYPE; gone notify.deleted_event%ROWTYPE; next_seq bigint; new_id uuid;
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_publisher IS NULL OR p_key IS NULL OR p_topic IS NULL OR p_payload IS NULL
 OR octet_length(p_key) NOT BETWEEN 1 AND 128 OR octet_length(p_topic)>255
 OR p_topic COLLATE "C" !~ '^[a-z0-9][a-z0-9_-]{0,63}(/[a-z0-9][a-z0-9_-]{0,63}){0,7}$'
 OR p_topic ~ '[[:cntrl:]]' OR jsonb_typeof(p_payload)<>'object' OR octet_length(p_payload::text)>16384
 THEN RAISE EXCEPTION 'invalid publication' USING ERRCODE='22023'; END IF;
 INSERT INTO notify.stream(tenant,recipient) VALUES(p_tenant,p_recipient) ON CONFLICT DO NOTHING;
 PERFORM 1 FROM notify.stream s WHERE s.tenant=p_tenant AND s.recipient=p_recipient FOR UPDATE;
 SELECT e.* INTO old FROM notify.event e WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.publisher=p_publisher AND e.idempotency_key=p_key;
 IF FOUND THEN
  IF old.topic IS DISTINCT FROM p_topic OR old.payload IS DISTINCT FROM p_payload THEN
   RAISE EXCEPTION 'idempotency conflict' USING ERRCODE='23505';
  END IF;
  RETURN QUERY SELECT old.event_id,old.seq,false; RETURN;
 END IF;
 SELECT d.* INTO gone FROM notify.deleted_event d WHERE d.tenant=p_tenant AND d.recipient=p_recipient AND d.publisher=p_publisher
  AND d.key_hash=sha256(convert_to(p_key,'UTF8'));
 IF FOUND THEN RETURN QUERY SELECT gone.event_id,gone.seq,false; RETURN; END IF;
 UPDATE notify.stream s SET last_seq=s.last_seq+1 WHERE s.tenant=p_tenant AND s.recipient=p_recipient RETURNING s.last_seq INTO next_seq;
 INSERT INTO notify.event(tenant,recipient,publisher,idempotency_key,seq,topic,payload)
 VALUES(p_tenant,p_recipient,p_publisher,p_key,next_seq,p_topic,p_payload) RETURNING notify.event.event_id INTO new_id;
 INSERT INTO notify.outbox(tenant,recipient,event_id) VALUES(p_tenant,p_recipient,new_id);
 RETURN QUERY SELECT new_id,next_seq,true;
END $$;

-- Deletes the named notifications and stops any delivery still pending for them. IDs that are
-- unknown, already deleted or someone else's are ignored; the count covers actual deletions.
CREATE FUNCTION notify_access.delete_events(p_tenant uuid,p_recipient uuid,p_events uuid[])
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE n integer;
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_events IS NULL OR array_ndims(p_events) IS DISTINCT FROM 1
 OR cardinality(p_events) NOT BETWEEN 1 AND 100 OR array_position(p_events,NULL) IS NOT NULL
 THEN RAISE EXCEPTION 'invalid deletion' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.delete_events FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'deletion denied' USING ERRCODE='42501'; END IF;
 -- The stream lock orders this against publish, so a simultaneous retry finds either the
 -- event or its deletion record, never neither.
 PERFORM 1 FROM notify.stream s WHERE s.tenant=p_tenant AND s.recipient=p_recipient FOR UPDATE;
 -- Waits for a worker that is reading the content right now; its lease is then gone.
 PERFORM 1 FROM notify.outbox o WHERE o.tenant=p_tenant AND o.recipient=p_recipient AND o.event_id=ANY(p_events)
 ORDER BY o.event_id FOR UPDATE;
 INSERT INTO notify.deleted_event(tenant,recipient,publisher,key_hash,event_id,seq)
 SELECT e.tenant,e.recipient,e.publisher,sha256(convert_to(e.idempotency_key,'UTF8')),e.event_id,e.seq
 FROM notify.event e WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.event_id=ANY(p_events);
 DELETE FROM notify.outbox o WHERE o.tenant=p_tenant AND o.recipient=p_recipient AND o.event_id=ANY(p_events);
 DELETE FROM notify.event e WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.event_id=ANY(p_events);
 GET DIAGNOSTICS n=ROW_COUNT; RETURN n;
END $$;
ALTER FUNCTION notify_access.delete_events(uuid,uuid,uuid[]) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.delete_events(uuid,uuid,uuid[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.delete_events(uuid,uuid,uuid[]) TO notify_recipient;
COMMIT;
