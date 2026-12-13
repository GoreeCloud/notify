-- GoreeCloud original source, MIT. Internal database foundation; not a public API.
BEGIN;
CREATE SCHEMA notify;
REVOKE ALL ON SCHEMA notify FROM PUBLIC;
CREATE TABLE notify.stream (
 tenant uuid NOT NULL, recipient uuid NOT NULL, last_seq bigint NOT NULL DEFAULT 0 CHECK(last_seq >= 0),
 PRIMARY KEY(tenant,recipient)
);
CREATE TABLE notify.event (
 tenant uuid NOT NULL, recipient uuid NOT NULL, publisher uuid NOT NULL,
 idempotency_key text NOT NULL CHECK(octet_length(idempotency_key) BETWEEN 1 AND 128),
 event_id uuid NOT NULL DEFAULT gen_random_uuid(),
 seq bigint NOT NULL CHECK(seq>0),
 topic text NOT NULL CHECK(octet_length(topic)<=255 AND topic COLLATE "C" ~ '^[a-z0-9][a-z0-9_-]{0,63}(/[a-z0-9][a-z0-9_-]{0,63}){0,7}$' AND topic !~ '[[:cntrl:]]'),
 payload jsonb NOT NULL CHECK(jsonb_typeof(payload)='object' AND octet_length(payload::text)<=16384),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant,recipient,event_id),
 UNIQUE(tenant,recipient,seq), UNIQUE(tenant,recipient,publisher,idempotency_key),
 FOREIGN KEY(tenant,recipient) REFERENCES notify.stream(tenant,recipient)
);
CREATE TABLE notify.outbox (
 tenant uuid NOT NULL, recipient uuid NOT NULL, event_id uuid NOT NULL,
 state text NOT NULL DEFAULT 'pending' CHECK(state IN ('pending','leased','dispatched','dead')),
 attempts integer NOT NULL DEFAULT 0 CHECK(attempts BETWEEN 0 AND 5),
 generation bigint NOT NULL DEFAULT 0 CHECK(generation>=0),
 due_at timestamptz NOT NULL DEFAULT clock_timestamp(), lease_until timestamptz,
 PRIMARY KEY(tenant,recipient,event_id),
 FOREIGN KEY(tenant,recipient,event_id) REFERENCES notify.event(tenant,recipient,event_id),
 CHECK((state='leased')=(lease_until IS NOT NULL))
);
CREATE INDEX outbox_due ON notify.outbox(tenant,due_at) WHERE state IN ('pending','leased');

-- Serializes commits per recipient stream so replay cannot skip an uncommitted lower sequence.
-- Same scoped key + identical request returns the prior event; different data is a conflict.
CREATE FUNCTION notify.publish(p_tenant uuid,p_recipient uuid,p_publisher uuid,p_key text,p_topic text,p_payload jsonb)
RETURNS TABLE(event_id uuid,seq bigint,created boolean)
LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
DECLARE old notify.event%ROWTYPE; next_seq bigint; new_id uuid;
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
 UPDATE notify.stream s SET last_seq=s.last_seq+1 WHERE s.tenant=p_tenant AND s.recipient=p_recipient RETURNING s.last_seq INTO next_seq;
 INSERT INTO notify.event(tenant,recipient,publisher,idempotency_key,seq,topic,payload)
 VALUES(p_tenant,p_recipient,p_publisher,p_key,next_seq,p_topic,p_payload) RETURNING notify.event.event_id INTO new_id;
 INSERT INTO notify.outbox(tenant,recipient,event_id) VALUES(p_tenant,p_recipient,new_id);
 RETURN QUERY SELECT new_id,next_seq,true;
END $$;

CREATE FUNCTION notify.replay(p_tenant uuid,p_recipient uuid,p_after bigint,p_limit integer)
RETURNS TABLE(event_id uuid,seq bigint,topic text,payload jsonb,created_at timestamptz)
LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_after IS NULL OR p_after<0 OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 100
 THEN RAISE EXCEPTION 'invalid replay request' USING ERRCODE='22023'; END IF;
 RETURN QUERY SELECT e.event_id,e.seq,e.topic,e.payload,e.created_at FROM notify.event e
 WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.seq>p_after ORDER BY e.seq LIMIT p_limit;
END $$;

-- A claim is a fenced, bounded lease; provider I/O never occurs in a DB transaction.
CREATE FUNCTION notify.claim(p_tenant uuid,p_lease_seconds integer)
RETURNS TABLE(recipient uuid,event_id uuid,generation bigint,attempts integer)
LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
BEGIN
 IF p_tenant IS NULL OR p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 5 AND 300
 THEN RAISE EXCEPTION 'invalid lease' USING ERRCODE='22023'; END IF;
 RETURN QUERY WITH candidate AS (
 SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o
 WHERE o.tenant=p_tenant AND o.attempts<5 AND
 ((o.state='pending' AND o.due_at<=clock_timestamp()) OR (o.state='leased' AND o.lease_until<=clock_timestamp()))
 ORDER BY o.due_at,o.event_id LIMIT 1 FOR UPDATE SKIP LOCKED
 )
 UPDATE notify.outbox o SET state='leased', attempts=o.attempts+1,generation=o.generation+1,
 lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds)
 FROM candidate c WHERE (o.tenant,o.recipient,o.event_id)=(c.tenant,c.recipient,c.event_id)
 RETURNING o.recipient,o.event_id,o.generation,o.attempts;
END $$;

CREATE FUNCTION notify.finish(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint,p_dispatched boolean,p_delay_seconds integer)
RETURNS boolean LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_event IS NULL OR p_generation IS NULL OR p_generation<=0 OR p_dispatched IS NULL
 OR p_delay_seconds IS NULL OR p_delay_seconds NOT BETWEEN 0 AND 3600
 OR (NOT p_dispatched AND p_delay_seconds<1)
 THEN RAISE EXCEPTION 'invalid completion' USING ERRCODE='22023'; END IF;
 UPDATE notify.outbox o SET state=CASE WHEN p_dispatched THEN 'dispatched' WHEN o.attempts=5 THEN 'dead' ELSE 'pending' END,
 lease_until=NULL,due_at=clock_timestamp()+make_interval(secs=>p_delay_seconds)
 WHERE o.tenant=p_tenant AND o.recipient=p_recipient AND o.event_id=p_event
 AND o.state='leased' AND o.generation=p_generation AND o.lease_until>clock_timestamp();
 RETURN FOUND;
END $$;

-- Bounded cleanup of exhausted crashed leases; no unbounded background transaction.
CREATE FUNCTION notify.reap(p_tenant uuid,p_limit integer)
RETURNS integer LANGUAGE plpgsql SET search_path=pg_catalog,notify AS $$
DECLARE n integer;
BEGIN
 IF p_tenant IS NULL OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 100
 THEN RAISE EXCEPTION 'invalid reap request' USING ERRCODE='22023'; END IF;
 WITH exhausted AS (SELECT o.tenant,o.recipient,o.event_id FROM notify.outbox o
 WHERE o.tenant=p_tenant AND o.state='leased' AND o.attempts=5 AND o.lease_until<=clock_timestamp()
 LIMIT p_limit FOR UPDATE SKIP LOCKED)
 UPDATE notify.outbox o SET state='dead',lease_until=NULL FROM exhausted e
 WHERE (o.tenant,o.recipient,o.event_id)=(e.tenant,e.recipient,e.event_id);
 GET DIAGNOSTICS n=ROW_COUNT; RETURN n;
END $$;

REVOKE ALL ON ALL TABLES IN SCHEMA notify FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA notify FROM PUBLIC;
COMMIT;
