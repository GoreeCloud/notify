-- Original GoreeCloud MIT source. Transactional migration after 001-012.
-- A person can send one harmless alert to their own devices, to see that alerts really arrive.
-- It takes the ordinary way through inbox, consent, queue and stream. Its words are fixed here,
-- so nobody can use it to send a message. No existing event, consent or grant changes.
BEGIN;
-- Notify itself. No login may ever be allowed to publish under this identity.
ALTER TABLE notify_access.publish_grant ADD CONSTRAINT publish_grant_not_notify
 CHECK(publisher<>'00000000-0000-4000-8000-000000000001');
GRANT INSERT ON notify_access.publisher_profile TO notify_access_owner;

-- Asking is the consent, and only for this source. A test comes during quiet hours too, because
-- the person is waiting for it. Asking again within ten seconds returns the same alert, so a
-- repeated request does not ring twice. At most twelve an hour, because each one stays in the inbox.
CREATE FUNCTION notify_access.send_test_alert(p_tenant uuid,p_recipient uuid)
RETURNS TABLE(event_id uuid,seq bigint,created_at timestamptz,created boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE me CONSTANT uuid:='00000000-0000-4000-8000-000000000001'; kind CONSTANT text:='notify/test';
 last record; made record;
BEGIN
 PERFORM notify_access.require_device_grant(p_tenant,p_recipient,false);
 -- The lock that publish takes anyway. Taken first, so that two requests see each other.
 INSERT INTO notify.stream(tenant,recipient) VALUES(p_tenant,p_recipient) ON CONFLICT DO NOTHING;
 PERFORM 1 FROM notify.stream s WHERE s.tenant=p_tenant AND s.recipient=p_recipient FOR UPDATE;
 SELECT e.event_id,e.seq,e.created_at INTO last FROM notify.event e
 WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.publisher=me ORDER BY e.seq DESC LIMIT 1;
 IF last.created_at>clock_timestamp()-interval '10 seconds' THEN
  RETURN QUERY SELECT last.event_id,last.seq,last.created_at,false; RETURN;
 END IF;
 IF (SELECT count(*) FROM notify.event e WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.publisher=me
  AND e.created_at>clock_timestamp()-interval '1 hour')>=12
 THEN RAISE EXCEPTION 'too many test alerts' USING ERRCODE='53400'; END IF;
 -- An operator's own source may already have this name. Then there is no test: an alert whose
 -- sender has no name, or a second source with the same name, would be worse.
 INSERT INTO notify_access.publisher_profile(tenant,publisher,display_name) VALUES(p_tenant,me,'Notify') ON CONFLICT DO NOTHING;
 IF NOT EXISTS (SELECT 1 FROM notify_access.publisher_profile p WHERE p.tenant=p_tenant AND p.publisher=me)
 THEN RAISE EXCEPTION 'test alert unavailable' USING ERRCODE='P0002'; END IF;
 INSERT INTO notify_access.delivery_consent AS c(tenant,recipient,publisher,topic,enabled,allow_since,during_quiet)
 VALUES(p_tenant,p_recipient,me,kind,true,clock_timestamp(),true)
 ON CONFLICT ON CONSTRAINT delivery_consent_pkey DO UPDATE SET enabled=true,during_quiet=true,
  allow_since=CASE WHEN c.enabled THEN c.allow_since ELSE clock_timestamp() END
 WHERE NOT (c.enabled AND c.during_quiet);
 SELECT p.event_id,p.seq INTO made FROM notify.publish(p_tenant,p_recipient,me,gen_random_uuid()::text,kind,
  '{"title":"Test alert","body":"You asked for this alert. Alerts from your server reach you.","level":"info"}') p;
 RETURN QUERY SELECT made.event_id,made.seq,e.created_at,true FROM notify.event e
 WHERE e.tenant=p_tenant AND e.recipient=p_recipient AND e.event_id=made.event_id;
END $$;

-- As in 012, without Notify itself: nobody else can use that source, so there is nothing to decide.
CREATE OR REPLACE FUNCTION notify_access.list_delivery_consent(p_tenant uuid,p_recipient uuid,p_after_publisher uuid,p_after_topic text,p_limit integer)
RETURNS TABLE(publisher uuid,publisher_name text,topic text,enabled boolean,allow_since timestamptz,can_enable boolean,during_quiet boolean)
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
  CASE WHEN c.enabled THEN c.allow_since END,s.available AND p.display_name IS NOT NULL,
  coalesce(c.enabled AND c.during_quiet,false)
 FROM (
  SELECT u.publisher,u.topic,bool_or(u.available) AS available FROM (
   SELECT g.publisher,g.topic,true AS available FROM notify_access.publish_grant g
   JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
   WHERE g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.consent
   UNION ALL
   SELECT d.publisher,d.topic,false FROM notify_access.delivery_consent d
   WHERE d.tenant=p_tenant AND d.recipient=p_recipient
   AND d.publisher<>'00000000-0000-4000-8000-000000000001'
  ) u GROUP BY u.publisher,u.topic
 ) s
 LEFT JOIN notify_access.publisher_profile p ON p.tenant=p_tenant AND p.publisher=s.publisher
 LEFT JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,s.publisher,s.topic)
 WHERE p_after_publisher IS NULL OR (s.publisher,s.topic COLLATE "C")>(p_after_publisher,p_after_topic COLLATE "C")
 ORDER BY s.publisher,s.topic COLLATE "C" LIMIT p_limit;
END $$;

ALTER FUNCTION notify_access.send_test_alert(uuid,uuid) OWNER TO notify_access_owner;
REVOKE ALL ON FUNCTION notify_access.send_test_alert(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION notify_access.send_test_alert(uuid,uuid) TO notify_recipient;
COMMIT;
