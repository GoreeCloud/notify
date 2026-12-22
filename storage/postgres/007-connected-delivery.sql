-- Original GoreeCloud MIT source. Transactional migration after 001-006.
-- Every claim spends one of five attempts. A sender for connected devices must therefore
-- claim only for recipients it can reach now, and return a lease that it never used.
-- Otherwise a device that is offline for a while would leave its events permanently dead.
-- No existing row or function is changed.
BEGIN;
CREATE FUNCTION notify_access.claim_delivery(p_tenant uuid,p_lease_seconds integer,p_recipients uuid[])
RETURNS TABLE(recipient uuid,event_id uuid,generation bigint,attempts integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid;
BEGIN
 IF p_tenant IS NULL OR p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 5 AND 300
 OR p_recipients IS NULL OR array_ndims(p_recipients) IS DISTINCT FROM 1
 OR cardinality(p_recipients) NOT BETWEEN 1 AND 256 OR array_position(p_recipients,NULL) IS NOT NULL
 THEN RAISE EXCEPTION 'invalid delivery lease' USING ERRCODE='22023'; END IF;
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 RETURN QUERY WITH candidate AS (
   SELECT o.tenant,o.recipient,o.event_id
   FROM notify.outbox o
   JOIN notify.event e ON (e.tenant,e.recipient,e.event_id)=(o.tenant,o.recipient,o.event_id)
   JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
   WHERE o.tenant=p_tenant AND o.recipient=ANY(p_recipients) AND o.attempts<5 AND c.enabled AND e.created_at>=c.allow_since AND
   ((o.state='pending' AND o.due_at<=clock_timestamp()) OR (o.state='leased' AND o.lease_until<=clock_timestamp()))
   ORDER BY o.due_at,o.event_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED FOR SHARE OF c SKIP LOCKED
 )
 UPDATE notify.outbox o SET state='leased',attempts=o.attempts+1,generation=o.generation+1,
 lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds),lease_actor=actor,lease_actor_name=session_user
 FROM candidate j WHERE (o.tenant,o.recipient,o.event_id)=(j.tenant,j.recipient,j.event_id)
 RETURNING o.recipient,o.event_id,o.generation,o.attempts;
END $$;

-- Return a live lease when nothing was handed to a device. The attempt is given back; the
-- generation is not, so the released lease can never be used again. A worker must not call
-- this once any byte may have left: that outcome is unknown and has to count.
CREATE FUNCTION notify_access.release_delivery(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid;
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_event IS NULL OR p_generation IS NULL OR p_generation<=0
 THEN RAISE EXCEPTION 'invalid delivery release' USING ERRCODE='22023'; END IF;
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 UPDATE notify.outbox o SET state='pending',attempts=o.attempts-1,lease_until=NULL,lease_actor=NULL,lease_actor_name=NULL
 WHERE (o.tenant,o.recipient,o.event_id)=(p_tenant,p_recipient,p_event) AND o.generation=p_generation
 AND o.state='leased' AND o.lease_actor=actor AND o.lease_actor_name=session_user AND o.lease_until>clock_timestamp();
 RETURN FOUND;
END $$;

ALTER FUNCTION notify_access.claim_delivery(uuid,integer,uuid[]) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.release_delivery(uuid,uuid,uuid,bigint) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.claim_delivery(uuid,integer,uuid[]),notify_access.release_delivery(uuid,uuid,uuid,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.claim_delivery(uuid,integer,uuid[]),notify_access.release_delivery(uuid,uuid,uuid,bigint) TO notify_worker;
COMMIT;
