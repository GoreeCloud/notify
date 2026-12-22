-- Original GoreeCloud MIT source. Transactional migration after 001-005.
-- Lets an authorized recipient session see named publishers and grant or revoke delivery
-- consent per publisher and topic. No existing consent, event or outbox row is changed.
BEGIN;
-- Operator-maintained names shown to recipients. Consent cannot be granted to a publisher
-- without one, because the recipient could not tell who they are agreeing to.
CREATE TABLE notify_access.publisher_profile (
 tenant uuid NOT NULL, publisher uuid NOT NULL,
 display_name text NOT NULL CHECK(
  char_length(display_name) BETWEEN 1 AND 80 AND display_name IS NFC NORMALIZED
  AND display_name !~ '^[[:space:]]|[[:space:]]$|[[:cntrl:]]'
  -- Invisible and direction-changing characters could disguise one name as another.
  AND display_name !~ U&'[\00AD\061C\200B-\200F\2028-\202E\2060-\206F\FEFF]'),
 PRIMARY KEY(tenant,publisher)
);
CREATE UNIQUE INDEX publisher_profile_name ON notify_access.publisher_profile(tenant,lower(normalize(display_name,NFKC)));
CREATE INDEX publish_grant_stream ON notify_access.publish_grant(tenant,recipient);

-- Reading an inbox does not imply authority to change consent.
ALTER TABLE notify_access.read_grant ADD COLUMN manage_consent boolean NOT NULL DEFAULT false;

-- Append-only record of every consent change, including direct administrator changes.
-- Holds the name the recipient was shown at the time. Changes before 006 are not known.
CREATE TABLE notify_access.delivery_consent_history (
 change_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 tenant uuid NOT NULL, recipient uuid NOT NULL, publisher uuid NOT NULL, topic text NOT NULL,
 publisher_name text, action text NOT NULL CHECK(action IN ('enabled','disabled','removed')),
 allow_since timestamptz NOT NULL, actor_name name NOT NULL,
 changed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX delivery_consent_history_stream ON notify_access.delivery_consent_history(tenant,recipient,change_id);
REVOKE ALL ON notify_access.publisher_profile,notify_access.delivery_consent_history FROM PUBLIC;
GRANT SELECT ON notify_access.publisher_profile TO notify_access_owner;
GRANT INSERT ON notify_access.delivery_consent_history TO notify_access_owner;
GRANT INSERT,UPDATE(allow_since) ON notify_access.delivery_consent TO notify_access_owner;

CREATE FUNCTION notify_access.record_consent_change() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE r notify_access.delivery_consent%ROWTYPE; act text;
BEGIN
 IF TG_OP='DELETE' THEN r:=OLD; act:='removed';
 ELSE
  IF TG_OP='UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN RETURN NULL; END IF;
  r:=NEW; act:=CASE WHEN NEW.enabled THEN 'enabled' ELSE 'disabled' END;
 END IF;
 INSERT INTO notify_access.delivery_consent_history(tenant,recipient,publisher,topic,publisher_name,action,allow_since,actor_name)
 VALUES(r.tenant,r.recipient,r.publisher,r.topic,
  (SELECT p.display_name FROM notify_access.publisher_profile p WHERE p.tenant=r.tenant AND p.publisher=r.publisher),
  act,r.allow_since,session_user);
 RETURN NULL;
END $$;
ALTER FUNCTION notify_access.record_consent_change() OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.record_consent_change() FROM PUBLIC;
CREATE TRIGGER delivery_consent_change AFTER INSERT OR UPDATE OR DELETE ON notify_access.delivery_consent
 FOR EACH ROW EXECUTE FUNCTION notify_access.record_consent_change();

-- Sources this recipient can decide about: publishers currently allowed to publish to the
-- stream, plus anything already decided. The cursor is the last (publisher, topic) seen.
CREATE FUNCTION notify_access.list_delivery_consent(p_tenant uuid,p_recipient uuid,p_after_publisher uuid,p_after_topic text,p_limit integer)
RETURNS TABLE(publisher uuid,publisher_name text,topic text,enabled boolean,allow_since timestamptz,can_enable boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 100
 OR (p_after_publisher IS NULL)<>(p_after_topic IS NULL) OR octet_length(p_after_topic)>255
 THEN RAISE EXCEPTION 'invalid consent listing' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.manage_consent FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'consent management denied' USING ERRCODE='42501'; END IF;
 RETURN QUERY
 SELECT s.publisher,p.display_name,s.topic,coalesce(c.enabled,false),
  CASE WHEN c.enabled THEN c.allow_since END,s.available AND p.display_name IS NOT NULL
 FROM (
  SELECT u.publisher,u.topic,bool_or(u.available) AS available FROM (
   SELECT g.publisher,g.topic,true AS available FROM notify_access.publish_grant g
   JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
   WHERE g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.consent
   UNION ALL
   SELECT d.publisher,d.topic,false FROM notify_access.delivery_consent d
   WHERE d.tenant=p_tenant AND d.recipient=p_recipient
  ) u GROUP BY u.publisher,u.topic
 ) s
 LEFT JOIN notify_access.publisher_profile p ON p.tenant=p_tenant AND p.publisher=s.publisher
 LEFT JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,s.publisher,s.topic)
 WHERE p_after_publisher IS NULL OR (s.publisher,s.topic COLLATE "C")>(p_after_publisher,p_after_topic COLLATE "C")
 ORDER BY s.publisher,s.topic COLLATE "C" LIMIT p_limit;
END $$;

-- Granting starts now: events published earlier are never delivered retroactively, including
-- after a revoke and re-grant. Repeating the current choice changes nothing.
-- Revoking always works, even when the publisher is no longer available.
CREATE FUNCTION notify_access.set_delivery_consent(p_tenant uuid,p_recipient uuid,p_publisher uuid,p_topic text,p_enabled boolean)
RETURNS TABLE(publisher_name text,enabled boolean,allow_since timestamptz,changed boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE shown text; since timestamptz; did boolean;
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_publisher IS NULL OR p_topic IS NULL OR p_enabled IS NULL OR octet_length(p_topic)>255
 THEN RAISE EXCEPTION 'invalid consent change' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.manage_consent FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'consent management denied' USING ERRCODE='42501'; END IF;
 IF NOT p_enabled THEN
  UPDATE notify_access.delivery_consent c SET enabled=false
  WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,p_publisher,p_topic) AND c.enabled;
  did:=FOUND;
  -- Name only publishers this recipient already has a decision for.
  SELECT p.display_name INTO shown FROM notify_access.delivery_consent c
  JOIN notify_access.publisher_profile p ON p.tenant=c.tenant AND p.publisher=c.publisher
  WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,p_publisher,p_topic);
  RETURN QUERY SELECT shown,false,NULL::timestamptz,did; RETURN;
 END IF;
 SELECT p.display_name INTO shown FROM notify_access.publish_grant g
 JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 JOIN notify_access.publisher_profile p ON p.tenant=g.tenant AND p.publisher=g.publisher
 WHERE g.tenant=p_tenant AND g.recipient=p_recipient AND g.publisher=p_publisher AND g.topic=p_topic AND g.active AND g.consent
 LIMIT 1 FOR SHARE OF g;
 -- One answer for unknown, withdrawn and unnamed publishers, so callers cannot probe for them.
 IF NOT FOUND THEN RAISE EXCEPTION 'consent source unavailable' USING ERRCODE='P0002'; END IF;
 INSERT INTO notify_access.delivery_consent AS c(tenant,recipient,publisher,topic,enabled,allow_since)
 VALUES(p_tenant,p_recipient,p_publisher,p_topic,true,clock_timestamp())
 ON CONFLICT ON CONSTRAINT delivery_consent_pkey DO UPDATE SET enabled=true,allow_since=clock_timestamp()
 WHERE NOT c.enabled RETURNING c.allow_since INTO since;
 did:=FOUND;
 IF NOT did THEN
  SELECT c.allow_since INTO since FROM notify_access.delivery_consent c
  WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,p_publisher,p_topic);
 END IF;
 RETURN QUERY SELECT shown,true,since,did;
END $$;

-- Replay now says who published each event. Existing columns keep their names and order.
DROP FUNCTION notify_access.replay(uuid,uuid,bigint,integer);
CREATE FUNCTION notify_access.replay(p_tenant uuid,p_recipient uuid,p_after bigint,p_limit integer)
RETURNS TABLE(event_id uuid,seq bigint,topic text,payload jsonb,created_at timestamptz,publisher uuid,publisher_name text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'replay denied' USING ERRCODE='42501'; END IF;
 RETURN QUERY SELECT e.event_id,e.seq,e.topic,e.payload,e.created_at,o.publisher,p.display_name
 FROM notify.replay(p_tenant,p_recipient,p_after,p_limit) e
 JOIN notify.event o ON (o.tenant,o.recipient,o.event_id)=(p_tenant,p_recipient,e.event_id)
 LEFT JOIN notify_access.publisher_profile p ON p.tenant=p_tenant AND p.publisher=o.publisher
 ORDER BY e.seq;
END $$;

ALTER FUNCTION notify_access.list_delivery_consent(uuid,uuid,uuid,text,integer) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.set_delivery_consent(uuid,uuid,uuid,text,boolean) OWNER TO notify_access_owner;
ALTER FUNCTION notify_access.replay(uuid,uuid,bigint,integer) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.list_delivery_consent(uuid,uuid,uuid,text,integer),
 notify_access.set_delivery_consent(uuid,uuid,uuid,text,boolean),notify_access.replay(uuid,uuid,bigint,integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.list_delivery_consent(uuid,uuid,uuid,text,integer),
 notify_access.set_delivery_consent(uuid,uuid,uuid,text,boolean),notify_access.replay(uuid,uuid,bigint,integer) TO notify_recipient;
COMMIT;
