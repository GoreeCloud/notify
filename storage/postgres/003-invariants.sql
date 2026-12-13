-- Original GoreeCloud MIT source. Transactional migration after 001 and 002.
-- Reject new payloads that exceed the shared application replay nesting contract.
-- Existing incompatible payloads block migration; no event is deleted or rewritten.
BEGIN;
CREATE FUNCTION notify.payload_depth_valid(p_payload jsonb)
RETURNS boolean LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog,pg_temp AS $$
 WITH RECURSIVE containers(value,depth) AS (
   SELECT p_payload,1
   UNION ALL
   SELECT child.value,c.depth+1 FROM containers c
   CROSS JOIN LATERAL (
     SELECT e.value FROM pg_catalog.jsonb_each(
       CASE WHEN pg_catalog.jsonb_typeof(c.value)='object' THEN c.value ELSE '{}'::jsonb END) e
     UNION ALL
     SELECT a.value FROM pg_catalog.jsonb_array_elements(
       CASE WHEN pg_catalog.jsonb_typeof(c.value)='array' THEN c.value ELSE '[]'::jsonb END) a
   ) child
   WHERE c.depth<=32 AND pg_catalog.jsonb_typeof(child.value) IN ('array','object')
 )
 SELECT NOT EXISTS (SELECT 1 FROM containers WHERE depth>32);
$$;
REVOKE ALL ON FUNCTION notify.payload_depth_valid(jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify.payload_depth_valid(jsonb) TO notify_access_owner;
ALTER TABLE notify.event ADD CONSTRAINT payload_depth_bound CHECK (notify.payload_depth_valid(payload));

-- Clear metadata left by prior reaping; keep event/outbox records intact.
UPDATE notify.outbox SET lease_actor=NULL,lease_actor_name=NULL
 WHERE state<>'leased' AND (lease_actor IS NOT NULL OR lease_actor_name IS NOT NULL);
ALTER TABLE notify.outbox ADD CONSTRAINT lease_actor_only_while_leased
 CHECK (state='leased' OR (lease_actor IS NULL AND lease_actor_name IS NULL));

CREATE OR REPLACE FUNCTION notify.finish(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint,p_dispatched boolean,p_delay_seconds integer)
RETURNS boolean LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_event IS NULL OR p_generation IS NULL OR p_generation<=0 OR p_dispatched IS NULL
 OR p_delay_seconds IS NULL OR p_delay_seconds NOT BETWEEN 0 AND 3600
 OR (NOT p_dispatched AND p_delay_seconds<1)
 THEN RAISE EXCEPTION 'invalid completion' USING ERRCODE='22023'; END IF;
 UPDATE notify.outbox o SET state=CASE WHEN p_dispatched THEN 'dispatched' WHEN o.attempts=5 THEN 'dead' ELSE 'pending' END,
 lease_until=NULL,lease_actor=NULL,lease_actor_name=NULL,due_at=clock_timestamp()+make_interval(secs=>p_delay_seconds)
 WHERE o.tenant=p_tenant AND o.recipient=p_recipient AND o.event_id=p_event
 AND o.state='leased' AND o.generation=p_generation AND o.lease_until>clock_timestamp();
 RETURN FOUND;
END $$;

CREATE OR REPLACE FUNCTION notify.reap(p_tenant uuid,p_limit integer)
RETURNS integer LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
DECLARE n integer;
BEGIN
 IF p_tenant IS NULL OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 100
 THEN RAISE EXCEPTION 'invalid reap request' USING ERRCODE='22023'; END IF;
 WITH exhausted AS (SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o
 WHERE o.tenant=p_tenant AND o.state='leased' AND o.attempts=5 AND o.lease_until<=clock_timestamp()
 LIMIT p_limit FOR UPDATE SKIP LOCKED)
 UPDATE notify.outbox o SET state='dead',lease_until=NULL,lease_actor=NULL,lease_actor_name=NULL FROM exhausted e
 WHERE (o.tenant,o.recipient,o.event_id)=(e.tenant,e.recipient,e.event_id);
 GET DIAGNOSTICS n=ROW_COUNT; RETURN n;
END $$;

COMMIT;
