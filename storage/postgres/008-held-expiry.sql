-- Original GoreeCloud MIT source. Transactional migration after 001-006.
-- Number 007 is reserved for the device sender; this migration does not depend on it.
-- Ends delivery attempts for old events that current consent does not cover, so they stop
-- slowing every claim. Only the outbox row changes state: the event stays in the inbox.
-- Changes no existing row. Rebuilding the state check briefly locks and scans the outbox.
BEGIN;
ALTER TABLE notify.outbox DROP CONSTRAINT outbox_state_check;
ALTER TABLE notify.outbox ADD CONSTRAINT outbox_state_check
 CHECK(state IN ('pending','leased','dispatched','dead','expired'));

-- The operator chooses the age; there is no default. Events covered by consent are never
-- expired here, however old, so an outage cannot discard deliverable notifications.
CREATE FUNCTION notify_access.expire_held(p_tenant uuid,p_min_age_seconds integer,p_limit integer)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE cutoff timestamptz; n integer;
BEGIN
 IF p_tenant IS NULL OR p_min_age_seconds IS NULL OR p_min_age_seconds NOT BETWEEN 3600 AND 31536000
 OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 1000
 THEN RAISE EXCEPTION 'invalid expiry request' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 cutoff:=clock_timestamp()-make_interval(secs=>p_min_age_seconds);
 WITH stale AS (
  SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o
  JOIN notify.event e ON (e.tenant,e.recipient,e.event_id)=(o.tenant,o.recipient,o.event_id)
  WHERE o.tenant=p_tenant AND o.due_at<cutoff AND e.created_at<cutoff
  -- Includes leases abandoned after consent was revoked: no claim would ever pick them up.
  -- Exhausted leases (five attempts) still belong to reap.
  AND (o.state='pending' OR (o.state='leased' AND o.attempts<5 AND o.lease_until<=clock_timestamp()))
  AND NOT EXISTS (SELECT 1 FROM notify_access.delivery_consent c
   WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
   AND c.enabled AND e.created_at>=c.allow_since)
  ORDER BY o.due_at LIMIT p_limit FOR UPDATE OF o SKIP LOCKED
 )
 UPDATE notify.outbox o SET state='expired',lease_until=NULL,lease_actor=NULL,lease_actor_name=NULL
 FROM stale s WHERE (o.tenant,o.recipient,o.event_id)=(s.tenant,s.recipient,s.event_id);
 GET DIAGNOSTICS n=ROW_COUNT; RETURN n;
END $$;
ALTER FUNCTION notify_access.expire_held(uuid,integer,integer) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.expire_held(uuid,integer,integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.expire_held(uuid,integer,integer) TO notify_worker;
COMMIT;
