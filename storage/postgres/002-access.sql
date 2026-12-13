-- Original GoreeCloud source (MIT). Run only in a dedicated Notify database
-- as a reviewed migration administrator. No runtime login or credential is created.
BEGIN;
CREATE ROLE notify_access_owner NOLOGIN NOINHERIT NOSUPERUSER NOCREATEROLE NOCREATEDB NOBYPASSRLS;
CREATE ROLE notify_publisher NOLOGIN;
CREATE ROLE notify_recipient NOLOGIN;
CREATE ROLE notify_worker NOLOGIN;
CREATE SCHEMA notify_access;
REVOKE ALL ON SCHEMA notify_access FROM PUBLIC;

-- Bind grants to the authenticated PostgreSQL session principal, not caller-supplied identity.
-- Operator must remove obsolete grants on role deletion/recreation. No self-service enrollment.
CREATE TABLE notify_access.publish_grant (
 role_oid oid NOT NULL, role_name name NOT NULL, tenant uuid NOT NULL, recipient uuid NOT NULL,
 topic text NOT NULL, publisher uuid NOT NULL, active boolean NOT NULL DEFAULT false,
 consent boolean NOT NULL DEFAULT false,
 PRIMARY KEY(role_oid,role_name,tenant,recipient,topic)
);
CREATE TABLE notify_access.read_grant (
 role_oid oid NOT NULL, role_name name NOT NULL, tenant uuid NOT NULL, recipient uuid NOT NULL,
 active boolean NOT NULL DEFAULT false,
 PRIMARY KEY(role_oid,role_name,tenant,recipient)
);
CREATE TABLE notify_access.worker_grant (
 role_oid oid NOT NULL, role_name name NOT NULL, tenant uuid NOT NULL,
 active boolean NOT NULL DEFAULT false,
 PRIMARY KEY(role_oid,role_name,tenant)
);
ALTER TABLE notify.outbox ADD COLUMN lease_actor oid, ADD COLUMN lease_actor_name name;
ALTER TABLE notify.outbox ADD CONSTRAINT lease_actor_pair CHECK ((lease_actor IS NULL)=(lease_actor_name IS NULL));
REVOKE ALL ON ALL TABLES IN SCHEMA notify_access FROM PUBLIC;
GRANT USAGE ON SCHEMA notify,notify_access TO notify_access_owner;
-- Row locking requires UPDATE privilege; only the non-login definer has it.
GRANT SELECT, UPDATE(active) ON notify_access.publish_grant,notify_access.read_grant,notify_access.worker_grant TO notify_access_owner;
GRANT EXECUTE ON FUNCTION notify.publish(uuid,uuid,uuid,text,text,jsonb),notify.replay(uuid,uuid,bigint,integer),
 notify.claim(uuid,integer),notify.finish(uuid,uuid,uuid,bigint,boolean,integer),notify.reap(uuid,integer)
 TO notify_access_owner;
-- Internal invoker functions also need the underlying table privileges.
GRANT SELECT,INSERT,UPDATE(last_seq) ON notify.stream TO notify_access_owner;
GRANT SELECT,INSERT ON notify.event TO notify_access_owner;
GRANT SELECT,INSERT,UPDATE(state,attempts,generation,due_at,lease_until,lease_actor,lease_actor_name) ON notify.outbox TO notify_access_owner;

CREATE FUNCTION notify_access.publish(p_tenant uuid,p_recipient uuid,p_key text,p_topic text,p_payload jsonb)
RETURNS TABLE(event_id uuid,seq bigint,created boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor uuid;
BEGIN
 SELECT g.publisher INTO actor FROM notify_access.publish_grant g
 JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient
 AND g.topic=p_topic AND g.active AND g.consent FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'publication denied' USING ERRCODE='42501'; END IF;
 RETURN QUERY SELECT p.event_id,p.seq,p.created FROM notify.publish(p_tenant,p_recipient,actor,p_key,p_topic,p_payload) p;
END $$;

CREATE FUNCTION notify_access.replay(p_tenant uuid,p_recipient uuid,p_after bigint,p_limit integer)
RETURNS TABLE(event_id uuid,seq bigint,topic text,payload jsonb,created_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'replay denied' USING ERRCODE='42501'; END IF;
 RETURN QUERY SELECT e.event_id,e.seq,e.topic,e.payload,e.created_at FROM notify.replay(p_tenant,p_recipient,p_after,p_limit) e;
END $$;

CREATE FUNCTION notify_access.claim(p_tenant uuid,p_lease_seconds integer)
RETURNS TABLE(recipient uuid,event_id uuid,generation bigint,attempts integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid; job record;
BEGIN
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 SELECT * INTO job FROM notify.claim(p_tenant,p_lease_seconds);
 IF NOT FOUND THEN RETURN; END IF;
 UPDATE notify.outbox o SET lease_actor=actor,lease_actor_name=session_user
 WHERE o.tenant=p_tenant AND o.recipient=job.recipient AND o.event_id=job.event_id AND o.generation=job.generation;
 RETURN QUERY SELECT job.recipient,job.event_id,job.generation,job.attempts;
END $$;

CREATE FUNCTION notify_access.finish(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint,p_dispatched boolean,p_delay_seconds integer)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid; completed boolean;
BEGIN
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 -- Lock the exact lease before checking ownership. No other worker can finish it.
 PERFORM 1 FROM notify.outbox o WHERE o.tenant=p_tenant AND o.recipient=p_recipient AND o.event_id=p_event
 AND o.generation=p_generation AND o.state='leased' AND o.lease_actor=actor AND o.lease_actor_name=session_user FOR UPDATE;
 IF NOT FOUND THEN RETURN false; END IF;
 completed:=notify.finish(p_tenant,p_recipient,p_event,p_generation,p_dispatched,p_delay_seconds);
 IF completed THEN
 UPDATE notify.outbox o SET lease_actor=NULL,lease_actor_name=NULL
 WHERE o.tenant=p_tenant AND o.recipient=p_recipient AND o.event_id=p_event AND o.generation=p_generation;
 END IF;
 RETURN completed;
END $$;

CREATE FUNCTION notify_access.reap(p_tenant uuid,p_limit integer)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM 1 FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 RETURN notify.reap(p_tenant,p_limit);
END $$;

ALTER FUNCTION notify_access.publish(uuid,uuid,text,text,jsonb) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.replay(uuid,uuid,bigint,integer) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.claim(uuid,integer) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.finish(uuid,uuid,uuid,bigint,boolean,integer) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.reap(uuid,integer) OWNER TO notify_access_owner;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA notify_access FROM PUBLIC;
GRANT USAGE ON SCHEMA notify_access TO notify_publisher,notify_recipient,notify_worker;
GRANT EXECUTE ON FUNCTION notify_access.publish(uuid,uuid,text,text,jsonb) TO notify_publisher;
GRANT EXECUTE ON FUNCTION notify_access.replay(uuid,uuid,bigint,integer) TO notify_recipient;
GRANT EXECUTE ON FUNCTION notify_access.claim(uuid,integer),notify_access.finish(uuid,uuid,uuid,bigint,boolean,integer),notify_access.reap(uuid,integer) TO notify_worker;
COMMIT;
