-- Original GoreeCloud MIT source. Transactional migration after 001-011.
-- One daily quiet period for each recipient. Alerts wait during it and lose no attempt, unless
-- the recipient allowed that source during quiet hours. Nothing is quiet until someone asks.
-- No existing consent, event or outbox row changes its meaning.
BEGIN;
-- Minutes after midnight in the recipient's own time zone. A period may cross midnight.
-- These times say when a person sleeps, so turning quiet hours off deletes the row.
CREATE TABLE notify_access.quiet_hours (
 tenant uuid NOT NULL, recipient uuid NOT NULL,
 starts integer NOT NULL CHECK(starts BETWEEN 0 AND 1439),
 ends integer NOT NULL CHECK(ends BETWEEN 0 AND 1439),
 zone text NOT NULL CHECK(char_length(zone) BETWEEN 1 AND 64),
 PRIMARY KEY(tenant,recipient), CHECK(starts<>ends)
);
REVOKE ALL ON notify_access.quiet_hours FROM PUBLIC;
GRANT SELECT,INSERT,DELETE,UPDATE(starts,ends,zone) ON notify_access.quiet_hours TO notify_access_owner;

ALTER TABLE notify_access.delivery_consent ADD COLUMN during_quiet boolean NOT NULL DEFAULT false;
GRANT UPDATE(during_quiet) ON notify_access.delivery_consent TO notify_access_owner;
-- Null in older entries: the choice did not exist yet.
ALTER TABLE notify_access.delivery_consent_history ADD COLUMN during_quiet boolean;

-- The start minute is quiet, the end minute is not. If the server no longer knows the time
-- zone, nothing is quiet: an alert at a bad time is better than one that never comes.
CREATE FUNCTION notify_access.is_quiet(p_starts integer,p_ends integer,p_zone text,p_at timestamptz) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path=pg_catalog,pg_temp AS $$
DECLARE here timestamp; m integer;
BEGIN
 here:=p_at AT TIME ZONE p_zone;
 m:=extract(hour FROM here)*60+extract(minute FROM here);
 RETURN CASE WHEN p_starts<p_ends THEN m>=p_starts AND m<p_ends ELSE m>=p_starts OR m<p_ends END;
EXCEPTION WHEN invalid_parameter_value THEN RETURN false;
END $$;

-- Which of these recipients (or of all, for NULL) have quiet hours right now.
CREATE FUNCTION notify_access.quiet_recipients(p_tenant uuid,p_recipients uuid[]) RETURNS uuid[]
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT coalesce(array_agg(q.recipient),ARRAY[]::uuid[]) FROM notify_access.quiet_hours q
 WHERE q.tenant=p_tenant AND (p_recipients IS NULL OR q.recipient=ANY(p_recipients))
 AND notify_access.is_quiet(q.starts,q.ends,q.zone,clock_timestamp())
$$;

CREATE FUNCTION notify_access.require_consent_grant(p_tenant uuid,p_recipient uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL THEN RAISE EXCEPTION 'invalid quiet hours request' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.manage_consent FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'quiet hours denied' USING ERRCODE='42501'; END IF;
END $$;

-- No row means that quiet hours are off.
CREATE FUNCTION notify_access.get_quiet_hours(p_tenant uuid,p_recipient uuid)
RETURNS TABLE(starts integer,ends integer,zone text,quiet_now boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM notify_access.require_consent_grant(p_tenant,p_recipient);
 RETURN QUERY SELECT q.starts,q.ends,q.zone,notify_access.is_quiet(q.starts,q.ends,q.zone,clock_timestamp())
 FROM notify_access.quiet_hours q WHERE q.tenant=p_tenant AND q.recipient=p_recipient;
END $$;

-- Returns whether it is quiet now. Zones are named places such as America/Chicago, or UTC:
-- a fixed offset would be an hour wrong for half of the year.
CREATE FUNCTION notify_access.set_quiet_hours(p_tenant uuid,p_recipient uuid,p_starts integer,p_ends integer,p_zone text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM notify_access.require_consent_grant(p_tenant,p_recipient);
 IF p_starts IS NULL OR p_ends IS NULL OR p_zone IS NULL OR p_starts NOT BETWEEN 0 AND 1439 OR p_ends NOT BETWEEN 0 AND 1439
 OR p_starts=p_ends OR octet_length(p_zone)>64 OR (p_zone<>'UTC' AND p_zone !~ '^[A-Z][A-Za-z]+(/[A-Z][A-Za-z_-]+){1,2}$')
 OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_timezone_names z WHERE z.name=p_zone)
 THEN RAISE EXCEPTION 'invalid quiet hours' USING ERRCODE='22023'; END IF;
 INSERT INTO notify_access.quiet_hours AS q(tenant,recipient,starts,ends,zone) VALUES(p_tenant,p_recipient,p_starts,p_ends,p_zone)
 ON CONFLICT ON CONSTRAINT quiet_hours_pkey DO UPDATE SET starts=EXCLUDED.starts,ends=EXCLUDED.ends,zone=EXCLUDED.zone;
 RETURN notify_access.is_quiet(p_starts,p_ends,p_zone,clock_timestamp());
END $$;

-- True when there was something to delete.
CREATE FUNCTION notify_access.clear_quiet_hours(p_tenant uuid,p_recipient uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 PERFORM notify_access.require_consent_grant(p_tenant,p_recipient);
 DELETE FROM notify_access.quiet_hours q WHERE q.tenant=p_tenant AND q.recipient=p_recipient;
 RETURN FOUND;
END $$;

-- Both claims as in 004 and 007, but events that have to wait are left alone.
CREATE OR REPLACE FUNCTION notify_access.claim_delivery(p_tenant uuid,p_lease_seconds integer)
RETURNS TABLE(recipient uuid,event_id uuid,generation bigint,attempts integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid; quiet uuid[];
BEGIN
 IF p_tenant IS NULL OR p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 5 AND 300
 THEN RAISE EXCEPTION 'invalid delivery lease' USING ERRCODE='22023'; END IF;
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 quiet:=notify_access.quiet_recipients(p_tenant,NULL);
 RETURN QUERY WITH candidate AS (
   SELECT o.tenant,o.recipient,o.event_id
   FROM notify.outbox o
   JOIN notify.event e ON (e.tenant,e.recipient,e.event_id)=(o.tenant,o.recipient,o.event_id)
   JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
   WHERE o.tenant=p_tenant AND o.attempts<5 AND c.enabled AND e.created_at>=c.allow_since AND (c.during_quiet OR o.recipient<>ALL(quiet)) AND
   ((o.state='pending' AND o.due_at<=clock_timestamp()) OR (o.state='leased' AND o.lease_until<=clock_timestamp()))
   ORDER BY o.due_at,o.event_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED FOR SHARE OF c SKIP LOCKED
 )
 UPDATE notify.outbox o SET state='leased',attempts=o.attempts+1,generation=o.generation+1,
 lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds),lease_actor=actor,lease_actor_name=session_user
 FROM candidate j WHERE (o.tenant,o.recipient,o.event_id)=(j.tenant,j.recipient,j.event_id)
 RETURNING o.recipient,o.event_id,o.generation,o.attempts;
END $$;
CREATE OR REPLACE FUNCTION notify_access.claim_delivery(p_tenant uuid,p_lease_seconds integer,p_recipients uuid[])
RETURNS TABLE(recipient uuid,event_id uuid,generation bigint,attempts integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE actor oid; quiet uuid[];
BEGIN
 IF p_tenant IS NULL OR p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 5 AND 300
 OR p_recipients IS NULL OR array_ndims(p_recipients) IS DISTINCT FROM 1
 OR cardinality(p_recipients) NOT BETWEEN 1 AND 256 OR array_position(p_recipients,NULL) IS NOT NULL
 THEN RAISE EXCEPTION 'invalid delivery lease' USING ERRCODE='22023'; END IF;
 SELECT g.role_oid INTO actor FROM notify_access.worker_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.active FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'worker denied' USING ERRCODE='42501'; END IF;
 quiet:=notify_access.quiet_recipients(p_tenant,p_recipients);
 RETURN QUERY WITH candidate AS (
   SELECT o.tenant,o.recipient,o.event_id
   FROM notify.outbox o
   JOIN notify.event e ON (e.tenant,e.recipient,e.event_id)=(o.tenant,o.recipient,o.event_id)
   JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
   WHERE o.tenant=p_tenant AND o.recipient=ANY(p_recipients) AND o.attempts<5 AND c.enabled AND e.created_at>=c.allow_since AND (c.during_quiet OR o.recipient<>ALL(quiet)) AND
   ((o.state='pending' AND o.due_at<=clock_timestamp()) OR (o.state='leased' AND o.lease_until<=clock_timestamp()))
   ORDER BY o.due_at,o.event_id LIMIT 1 FOR UPDATE OF o SKIP LOCKED FOR SHARE OF c SKIP LOCKED
 )
 UPDATE notify.outbox o SET state='leased',attempts=o.attempts+1,generation=o.generation+1,
 lease_until=clock_timestamp()+make_interval(secs=>p_lease_seconds),lease_actor=actor,lease_actor_name=session_user
 FROM candidate j WHERE (o.tenant,o.recipient,o.event_id)=(j.tenant,j.recipient,j.event_id)
 RETURNING o.recipient,o.event_id,o.generation,o.attempts;
END $$;

-- As in 010. Quiet hours that began after the claim also hold the content back; the worker
-- then returns the lease and its attempt.
CREATE OR REPLACE FUNCTION notify_access.prepare_delivery(p_tenant uuid,p_recipient uuid,p_event uuid,p_generation bigint)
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
 SELECT e.topic,e.payload,e.created_at,e.seq,e.publisher,c.during_quiet INTO message FROM notify.event e
 JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(e.tenant,e.recipient,e.publisher,e.topic)
 WHERE (e.tenant,e.recipient,e.event_id)=(p_tenant,p_recipient,p_event)
 AND c.enabled AND e.created_at>=c.allow_since FOR SHARE OF c;
 IF NOT FOUND OR deadline<=clock_timestamp() THEN RETURN; END IF;
 IF NOT message.during_quiet AND cardinality(notify_access.quiet_recipients(p_tenant,ARRAY[p_recipient]))>0 THEN RETURN; END IF;
 RETURN QUERY SELECT message.topic,message.payload,message.created_at,message.seq,message.publisher,
  (SELECT p.display_name FROM notify_access.publisher_profile p WHERE p.tenant=p_tenant AND p.publisher=message.publisher);
END $$;

-- As in 006, and the history also says whether the source may deliver during quiet hours.
CREATE OR REPLACE FUNCTION notify_access.record_consent_change() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE r notify_access.delivery_consent%ROWTYPE; act text;
BEGIN
 IF TG_OP='DELETE' THEN r:=OLD; act:='removed';
 ELSE
  IF TG_OP='UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN RETURN NULL; END IF;
  r:=NEW; act:=CASE WHEN NEW.enabled THEN 'enabled' ELSE 'disabled' END;
 END IF;
 INSERT INTO notify_access.delivery_consent_history(tenant,recipient,publisher,topic,publisher_name,action,allow_since,during_quiet,actor_name)
 VALUES(r.tenant,r.recipient,r.publisher,r.topic,
  (SELECT p.display_name FROM notify_access.publisher_profile p WHERE p.tenant=r.tenant AND p.publisher=r.publisher),
  act,r.allow_since,r.during_quiet,session_user);
 RETURN NULL;
END $$;

-- One more column at the end.
DROP FUNCTION notify_access.list_delivery_consent(uuid,uuid,uuid,text,integer);
CREATE FUNCTION notify_access.list_delivery_consent(p_tenant uuid,p_recipient uuid,p_after_publisher uuid,p_after_topic text,p_limit integer)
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
  ) u GROUP BY u.publisher,u.topic
 ) s
 LEFT JOIN notify_access.publisher_profile p ON p.tenant=p_tenant AND p.publisher=s.publisher
 LEFT JOIN notify_access.delivery_consent c ON (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,s.publisher,s.topic)
 WHERE p_after_publisher IS NULL OR (s.publisher,s.topic COLLATE "C")>(p_after_publisher,p_after_topic COLLATE "C")
 ORDER BY s.publisher,s.topic COLLATE "C" LIMIT p_limit;
END $$;

-- As in 006, plus the choice for quiet hours. NULL keeps it. A new grant starts without it, and
-- revoking removes it. Changing it does not move the start time of the consent.
DROP FUNCTION notify_access.set_delivery_consent(uuid,uuid,uuid,text,boolean);
CREATE FUNCTION notify_access.set_delivery_consent(p_tenant uuid,p_recipient uuid,p_publisher uuid,p_topic text,p_enabled boolean,p_during_quiet boolean DEFAULT NULL)
RETURNS TABLE(publisher_name text,enabled boolean,allow_since timestamptz,changed boolean,during_quiet boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE shown text; since timestamptz; did boolean; loud boolean;
BEGIN
 IF p_tenant IS NULL OR p_recipient IS NULL OR p_publisher IS NULL OR p_topic IS NULL OR p_enabled IS NULL OR octet_length(p_topic)>255
 OR (p_during_quiet AND NOT p_enabled)
 THEN RAISE EXCEPTION 'invalid consent change' USING ERRCODE='22023'; END IF;
 PERFORM 1 FROM notify_access.read_grant g JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 WHERE r.rolname=session_user AND g.tenant=p_tenant AND g.recipient=p_recipient AND g.active AND g.manage_consent FOR SHARE OF g;
 IF NOT FOUND THEN RAISE EXCEPTION 'consent management denied' USING ERRCODE='42501'; END IF;
 IF NOT p_enabled THEN
  UPDATE notify_access.delivery_consent c SET enabled=false,during_quiet=false
  WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,p_publisher,p_topic) AND c.enabled;
  did:=FOUND;
  -- Name only publishers this recipient already has a decision for.
  SELECT p.display_name INTO shown FROM notify_access.delivery_consent c
  JOIN notify_access.publisher_profile p ON p.tenant=c.tenant AND p.publisher=c.publisher
  WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,p_publisher,p_topic);
  RETURN QUERY SELECT shown,false,NULL::timestamptz,did,false; RETURN;
 END IF;
 SELECT p.display_name INTO shown FROM notify_access.publish_grant g
 JOIN pg_catalog.pg_roles r ON r.oid=g.role_oid AND r.rolname=g.role_name
 JOIN notify_access.publisher_profile p ON p.tenant=g.tenant AND p.publisher=g.publisher
 WHERE g.tenant=p_tenant AND g.recipient=p_recipient AND g.publisher=p_publisher AND g.topic=p_topic AND g.active AND g.consent
 LIMIT 1 FOR SHARE OF g;
 -- One answer for unknown, withdrawn and unnamed publishers, so callers cannot probe for them.
 IF NOT FOUND THEN RAISE EXCEPTION 'consent source unavailable' USING ERRCODE='P0002'; END IF;
 INSERT INTO notify_access.delivery_consent AS c(tenant,recipient,publisher,topic,enabled,allow_since,during_quiet)
 VALUES(p_tenant,p_recipient,p_publisher,p_topic,true,clock_timestamp(),coalesce(p_during_quiet,false))
 ON CONFLICT ON CONSTRAINT delivery_consent_pkey DO UPDATE SET enabled=true,
  allow_since=CASE WHEN c.enabled THEN c.allow_since ELSE clock_timestamp() END,
  during_quiet=coalesce(p_during_quiet,c.enabled AND c.during_quiet)
 WHERE NOT c.enabled OR p_during_quiet<>c.during_quiet RETURNING c.allow_since,c.during_quiet INTO since,loud;
 did:=FOUND;
 IF NOT did THEN
  SELECT c.allow_since,c.during_quiet INTO since,loud FROM notify_access.delivery_consent c
  WHERE (c.tenant,c.recipient,c.publisher,c.topic)=(p_tenant,p_recipient,p_publisher,p_topic);
 END IF;
 RETURN QUERY SELECT shown,true,since,did,loud;
END $$;

DO $$ DECLARE f text; BEGIN
 FOREACH f IN ARRAY ARRAY['is_quiet(integer,integer,text,timestamptz)','quiet_recipients(uuid,uuid[])','require_consent_grant(uuid,uuid)',
  'get_quiet_hours(uuid,uuid)','set_quiet_hours(uuid,uuid,integer,integer,text)','clear_quiet_hours(uuid,uuid)',
  'list_delivery_consent(uuid,uuid,uuid,text,integer)','set_delivery_consent(uuid,uuid,uuid,text,boolean,boolean)'] LOOP
  EXECUTE 'ALTER FUNCTION notify_access.'||f||' OWNER TO notify_access_owner';
  EXECUTE 'REVOKE ALL ON FUNCTION notify_access.'||f||' FROM PUBLIC';
 END LOOP;
END $$;
GRANT EXECUTE ON FUNCTION notify_access.get_quiet_hours(uuid,uuid),notify_access.set_quiet_hours(uuid,uuid,integer,integer,text),
 notify_access.clear_quiet_hours(uuid,uuid),notify_access.list_delivery_consent(uuid,uuid,uuid,text,integer),
 notify_access.set_delivery_consent(uuid,uuid,uuid,text,boolean,boolean) TO notify_recipient;
COMMIT;
