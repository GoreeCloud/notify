-- Original GoreeCloud MIT source. Internal delivery admission only; no provider I/O.
BEGIN;
CREATE TABLE notify_access.delivery_consent (
 tenant uuid NOT NULL, recipient uuid NOT NULL, publisher uuid NOT NULL,
 topic text NOT NULL CHECK(octet_length(topic)<=255 AND topic COLLATE "C" ~ '^[a-z0-9][a-z0-9_-]{0,63}(/[a-z0-9][a-z0-9_-]{0,63}){0,7}$' AND topic !~ '[[:cntrl:]]'),
 enabled boolean NOT NULL DEFAULT false,
 allow_since timestamptz NOT NULL CHECK(isfinite(allow_since)),
 PRIMARY KEY(tenant,recipient,publisher,topic)
);
REVOKE ALL ON notify_access.delivery_consent FROM PUBLIC;
-- UPDATE privilege on one column is necessary for row locking; runtime roles have none.
GRANT SELECT,UPDATE(enabled) ON notify_access.delivery_consent TO notify_access_owner;

-- Claim only consent-eligible events. Skip locked jobs and consent rows rather than
-- spend retry attempts on disabled or currently changing consent.
CREATE FUNCTION notify_access.claim_delivery(p_tenant uuid,p_lease_seconds integer)
RETURNS TABLE(recipient uuid,event_id uuid,generation bigint,attempts integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid;
BEGIN
 IF p_tenant IS NULL OR p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 5 AND 300
 THEN RAISE EXCEPTION 'invalid delivery lease' USING ERRCODE='22023'; END IF;
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 RETURN QUERY WITH candidate AS (
   SELECT o.tenant,o.recipient,o.event_id
   FROM notify.outbox o
   JOIN notify.event e ON (e.tenant,e.recipient,e.event_id)=(o.tenant,o.recipient,o.event_id)
   JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
   WHERE o.tenant=p_tenant AND o.attempts<5 AND c.enabled AND e.created_at>=c.allow_since AND
   ((o.state='pending' AND o.due_at<=clock_timestamp()) OR (o.state='leased' AND o.lease_until<=clock_timestamp()))
   ORDER BY o.due_at,o.event_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED FOR SHARE OF c SKIP LOCKED
 )
 UPDATE notify.outbox o SET state='leased',attempts=o.attempts+1,generation=o.generation+1,
 lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds),lease_actor=actor,lease_actor_name=session_user
 FROM candidate j WHERE (o.tenant,o.recipient,o.event_id)=(j.tenant,j.recipient,j.event_id)
 RETURNING o.recipient,o.event_id,o.generation,o.attempts;
END $$;

-- Recheck current consent immediately before payload handoff, with transaction-level
-- ordering against revocation. No payload is returned for wrong or expired leases.
CREATE FUNCTION notify_access.prepare_delivery(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint)
RETURNS TABLE(topic text,payload jsonb,created_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid; deadline timestamptz; message record;
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_event IS NULL OR p_generation IS NULL OR p_generation<=0
 THEN RAISE EXCEPTION 'invalid delivery preparation' USING ERRCODE='22023'; END IF;
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 SELECT o.lease_until INTO deadline FROM notify.outbox o
 WHERE (o.tenant,o.recipient,o.event_id)=(p_tenant,p_recipient,p_event)
 AND o.generation=p_generation AND o.state='leased' AND o.lease_actor=actor AND o.lease_actor_name=session_user
 AND o.lease_until>clock_timestamp() FOR SHARE OF o;
 IF NOT FOUND THEN RETURN; END IF;
 SELECT e.topic,e.payload,e.created_at INTO message FROM notify.event e
 JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
 WHERE (e.tenant,e.recipient,e.event_id)=(p_tenant,p_recipient,p_event)
 AND c.enabled AND e.created_at>=c.allow_since FOR SHARE OF c;
 IF NOT FOUND OR deadline<=clock_timestamp() THEN RETURN; END IF;
 RETURN QUERY SELECT message.topic,message.payload,message.created_at;
END $$;

ALTER FUNCTION notify_access.claim_delivery(uuid,integer) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.prepare_delivery(uuid,uuid,uuid,bigint) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.claim_delivery(uuid,integer),notify_access.prepare_delivery(uuid,uuid,uuid,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.claim_delivery(uuid,integer),notify_access.prepare_delivery(uuid,uuid,uuid,bigint) TO notify_worker;
COMMIT;
