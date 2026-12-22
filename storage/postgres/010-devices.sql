-- Original GoreeCloud MIT source. Transactional migration after 001-008.
-- Number 009 belongs to recipient deletion; this migration does not depend on it.
-- A recipient's registered devices. Registration identifies a device and lets the recipient
-- remove it; it is not a credential. Prepared content now also names its publisher and
-- sequence, so that a device can show who sent it and sort it.
BEGIN;
CREATE TABLE notify_access.device (
 tenant uuid NOT NULL, recipient uuid NOT NULL, device uuid NOT NULL,
 display_name text NOT NULL CHECK(
  char_length(display_name) BETWEEN 1 AND 60 AND display_name IS NFC NORMALIZED
  AND display_name !~ '^[[:space:]]|[[:space:]]$|[[:cntrl:]]'
  AND display_name !~ U&'[\00AD\061C\200B-\200F\2028-\202E\2060-\206F\FEFF]'),
 registered_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 last_seen_at timestamptz,
 revoked_at timestamptz,
 PRIMARY KEY(tenant,recipient,device)
);
-- Reading an inbox does not imply receiving on devices or managing them.
ALTER TABLE notify_access.read_grant ADD COLUMN use_devices boolean NOT NULL DEFAULT false;
REVOKE ALL ON notify_access.device FROM PUBLIC;
GRANT SELECT,INSERT,DELETE,UPDATE(display_name,last_seen_at,revoked_at) ON notify_access.device TO notify_access_owner;

CREATE FUNCTION notify_access.require_device_grant(p_tenant uuid,p_recipient uuid,p_exclusive boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL THEN RAISE EXCEPTION 'invalid device request' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.use_devices FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'device use denied' USING ERRCODE='42501'; END IF;
 -- One registration change at a time per recipient, so the limit holds under concurrency.
 IF p_exclusive THEN PERFORM pg_advisory_xact_lock(hashtextextended('notify.device:'||p_tenant||':'||p_recipient,0)); END IF;
END $$;

-- The device chooses its own random ID, so repeating a request cannot register it twice.
-- A removed ID stays refused. The newest 100 removed IDs are remembered.
CREATE FUNCTION notify_access.register_device(p_tenant uuid,p_recipient uuid,p_device uuid,p_name text)
RETURNS TABLE(created boolean,registered_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE d notify_access.device%ROWTYPE;
BEGIN
 IF p_device IS NULL OR p_device='00000000-0000-0000-0000-000000000000' OR p_name IS NULL OR octet_length(p_name)>240
 THEN RAISE EXCEPTION 'invalid device' USING ERRCODE='22023'; END IF;
 PERFORM notify_access.require_device_grant(p_tenant,p_recipient,true);
 SELECT x.* INTO d FROM notify_access.device x WHERE (x.tenant,x.recipient,x.device)=(p_tenant,p_recipient,p_device);
 IF FOUND THEN
  IF d.revoked_at IS NOT NULL THEN RAISE EXCEPTION 'device unavailable' USING ERRCODE='P0002'; END IF;
  UPDATE notify_access.device x SET display_name=p_name WHERE (x.tenant,x.recipient,x.device)=(p_tenant,p_recipient,p_device);
  RETURN QUERY SELECT false,d.registered_at; RETURN;
 END IF;
 IF (SELECT count(*) FROM notify_access.device x WHERE x.tenant=p_tenant AND x.recipient=p_recipient AND x.revoked_at IS NULL)>=8
 THEN RAISE EXCEPTION 'device limit reached' USING ERRCODE='23505'; END IF;
 INSERT INTO notify_access.device AS x(tenant,recipient,device,display_name) VALUES(p_tenant,p_recipient,p_device,p_name)
 RETURNING x.registered_at INTO d.registered_at;
 RETURN QUERY SELECT true,d.registered_at;
END $$;

CREATE FUNCTION notify_access.list_devices(p_tenant uuid,p_recipient uuid)
RETURNS TABLE(device uuid,display_name text,registered_at timestamptz,last_seen_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM notify_access.require_device_grant(p_tenant,p_recipient,false);
 RETURN QUERY SELECT x.device,x.display_name,x.registered_at,x.last_seen_at FROM notify_access.device x
 WHERE x.tenant=p_tenant AND x.recipient=p_recipient AND x.revoked_at IS NULL ORDER BY x.registered_at,x.device;
END $$;

CREATE FUNCTION notify_access.revoke_device(p_tenant uuid,p_recipient uuid,p_device uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE did boolean;
BEGIN
 IF p_device IS NULL THEN RAISE EXCEPTION 'invalid device' USING ERRCODE='22023'; END IF;
 PERFORM notify_access.require_device_grant(p_tenant,p_recipient,true);
 UPDATE notify_access.device x SET revoked_at=clock_timestamp()
 WHERE (x.tenant,x.recipient,x.device)=(p_tenant,p_recipient,p_device) AND x.revoked_at IS NULL;
 did:=FOUND;
 DELETE FROM notify_access.device x WHERE x.tenant=p_tenant AND x.recipient=p_recipient AND x.device IN (
  SELECT y.device FROM notify_access.device y WHERE y.tenant=p_tenant AND y.recipient=p_recipient AND y.revoked_at IS NOT NULL
  ORDER BY y.revoked_at DESC,y.device OFFSET 100);
 RETURN did;
END $$;

-- True while the device may receive. Called when it connects and regularly while it stays
-- connected, so a removed device or a withdrawn grant ends an open connection.
CREATE FUNCTION notify_access.device_seen(p_tenant uuid,p_recipient uuid,p_device uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF p_device IS NULL THEN RAISE EXCEPTION 'invalid device' USING ERRCODE='22023'; END IF;
 PERFORM notify_access.require_device_grant(p_tenant,p_recipient,false);
 UPDATE notify_access.device x SET last_seen_at=clock_timestamp()
 WHERE (x.tenant,x.recipient,x.device)=(p_tenant,p_recipient,p_device) AND x.revoked_at IS NULL;
 RETURN FOUND;
END $$;

-- Same checks and locks as 004. Three columns are added at the end.
DROP FUNCTION notify_access.prepare_delivery(uuid,uuid,uuid,bigint);
CREATE FUNCTION notify_access.prepare_delivery(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint)
RETURNS TABLE(topic text,payload jsonb,created_at timestamptz,seq bigint,publisher uuid,publisher_name text)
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
 SELECT e.topic,e.payload,e.created_at,e.seq,e.publisher INTO message FROM notify.event e
 JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
 WHERE (e.tenant,e.recipient,e.event_id)=(p_tenant,p_recipient,p_event)
 AND c.enabled AND e.created_at>=c.allow_since FOR SHARE OF c;
 IF NOT FOUND OR deadline<=clock_timestamp() THEN RETURN; END IF;
 RETURN QUERY SELECT message.topic,message.payload,message.created_at,message.seq,message.publisher,
  (SELECT p.display_name FROM notify_access.publisher_profile p WHERE p.tenant=p_tenant AND p.publisher=message.publisher);
END $$;

DO $$ DECLARE f text; BEGIN
 FOREACH f IN ARRAY ARRAY['require_device_grant(uuid,uuid,boolean)','register_device(uuid,uuid,uuid,text)','list_devices(uuid,uuid)',
  'revoke_device(uuid,uuid,uuid)','device_seen(uuid,uuid,uuid)','prepare_delivery(uuid,uuid,uuid,bigint)'] LOOP
  EXECUTE 'ALTER FUNCTION notify_access.'||f||' OWNER TO notify_access_owner';
  EXECUTE 'REVOKE ALL ON FUNCTION notify_access.'||f||' FROM PUBLIC';
 END LOOP;
END $$;
GRANT EXECUTE ON FUNCTION notify_access.register_device(uuid,uuid,uuid,text),notify_access.list_devices(uuid,uuid),
 notify_access.revoke_device(uuid,uuid,uuid),notify_access.device_seen(uuid,uuid,uuid) TO notify_recipient;
GRANT EXECUTE ON FUNCTION notify_access.prepare_delivery(uuid,uuid,uuid,bigint) TO notify_worker;
COMMIT;
