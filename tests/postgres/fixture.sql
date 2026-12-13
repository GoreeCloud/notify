\set ON_ERROR_STOP on
-- Owner-only disposable fixture. Never execute against a real database.
CREATE ROLE notify_untrusted NOLOGIN;
DO $$
DECLARE t uuid:='00000000-0000-0000-0000-000000000001'; r uuid:='00000000-0000-0000-0000-000000000002';
 p uuid:='00000000-0000-0000-0000-000000000003'; foreign_t uuid:='00000000-0000-0000-0000-000000000004';
 other_r uuid:='00000000-0000-0000-0000-000000000005'; a record;b record;c record;
BEGIN
 SELECT * INTO a FROM notify.publish(t,r,p,'k','security/alerts','{"body":"synthetic"}');
 IF NOT a.created OR a.seq<>1 THEN RAISE EXCEPTION 'first publication'; END IF;
 SELECT * INTO b FROM notify.publish(t,r,p,'k','security/alerts','{"body":"synthetic"}');
 IF b.created OR b.event_id<>a.event_id OR b.seq<>1 THEN RAISE EXCEPTION 'duplicate'; END IF;
 BEGIN PERFORM notify.publish(t,r,p,'k','security/alerts','{"body":"changed"}'); RAISE EXCEPTION 'conflict not rejected'; EXCEPTION WHEN unique_violation THEN NULL; END;
 BEGIN PERFORM notify.publish(t,r,p,'bad','security//alerts','{}'); RAISE EXCEPTION 'invalid topic'; EXCEPTION WHEN invalid_parameter_value THEN NULL; END;
 BEGIN PERFORM notify.publish(t,r,p,'bad','security/alerts',to_jsonb(repeat('x',17000))); RAISE EXCEPTION 'invalid payload'; EXCEPTION WHEN invalid_parameter_value THEN NULL; END;
 BEGIN PERFORM notify.publish(t,r,p,'rollback','security/alerts','{}'); RAISE EXCEPTION 'rollback' USING ERRCODE='P0002'; EXCEPTION WHEN no_data_found THEN NULL; END;
 IF (SELECT count(*) FROM notify.event)<>1 OR (SELECT count(*) FROM notify.outbox)<>1 THEN RAISE EXCEPTION 'atomicity'; END IF;
 SELECT * INTO b FROM notify.publish(t,r,p,'k2','security/alerts','{}');
 IF b.seq<>2 THEN RAISE EXCEPTION 'rollback gap'; END IF;
 PERFORM notify.publish(foreign_t,r,p,'k','security/alerts','{}');
 PERFORM notify.publish(t,other_r,p,'k','security/alerts','{}');
 IF (SELECT count(*) FROM notify.replay(t,r,0,100))<>2 OR (SELECT count(*) FROM notify.replay(t,r,1,1))<>1
 OR (SELECT count(*) FROM notify.replay(t,r,2,100))<>0 THEN RAISE EXCEPTION 'replay scope'; END IF;
 BEGIN PERFORM notify.replay(t,r,0,101); RAISE EXCEPTION 'limit accepted'; EXCEPTION WHEN invalid_parameter_value THEN NULL; END;
 -- Separate queue scope to make outcomes deterministic.
 SELECT * INTO a FROM notify.publish('00000000-0000-0000-0000-000000000010',r,p,'q','queue','{}');
 t:='00000000-0000-0000-0000-000000000010';
 SELECT * INTO b FROM notify.claim(t,5);
 IF b.event_id<>a.event_id OR b.generation<>1 OR b.attempts<>1 THEN RAISE EXCEPTION 'claim'; END IF;
 IF EXISTS(SELECT 1 FROM notify.claim(t,5)) THEN RAISE EXCEPTION 'double lease'; END IF;
 IF notify.finish(foreign_t,r,a.event_id,1,true,0) THEN RAISE EXCEPTION 'foreign finish'; END IF;
 UPDATE notify.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE tenant=t;
 IF notify.finish(t,r,a.event_id,1,true,0) THEN RAISE EXCEPTION 'expired finish'; END IF;
 SELECT * INTO c FROM notify.claim(t,5);
 IF c.generation<>2 OR c.attempts<>2 THEN RAISE EXCEPTION 'reclaim'; END IF;
 IF notify.finish(t,r,a.event_id,1,true,0) THEN RAISE EXCEPTION 'stale generation'; END IF;
 IF NOT notify.finish(t,r,a.event_id,2,false,10) THEN RAISE EXCEPTION 'retry'; END IF;
 IF EXISTS(SELECT 1 FROM notify.claim(t,5)) THEN RAISE EXCEPTION 'premature retry'; END IF;
 UPDATE notify.outbox SET due_at=clock_timestamp()-interval '1 second' WHERE tenant=t;
 SELECT * INTO c FROM notify.claim(t,5);
 IF c.generation<>3 OR NOT notify.finish(t,r,a.event_id,3,true,0) THEN RAISE EXCEPTION 'dispatch'; END IF;
 IF notify.finish(t,r,a.event_id,3,true,0) THEN RAISE EXCEPTION 'duplicate finish'; END IF;
 IF (SELECT state FROM notify.outbox WHERE tenant=t)<>'dispatched' THEN RAISE EXCEPTION 'dispatch state'; END IF;
 SELECT * INTO a FROM notify.publish(t,r,p,'q2','queue','{}');
 FOR i IN 1..5 LOOP
 SELECT * INTO c FROM notify.claim(t,5);
 IF c.attempts<>i THEN RAISE EXCEPTION 'attempt count'; END IF;
 UPDATE notify.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE tenant=t AND event_id=a.event_id;
 END LOOP;
 IF EXISTS(SELECT 1 FROM notify.claim(t,5)) OR notify.reap(t,1)<>1 THEN RAISE EXCEPTION 'exhaustion'; END IF;
 IF (SELECT state FROM notify.outbox WHERE tenant=t AND event_id=a.event_id)<>'dead' THEN RAISE EXCEPTION 'dead state'; END IF;
 RAISE NOTICE 'PASS publication, idempotency, conflict, input, atomicity, cursor, scope, leases, fencing, retry, dispatch, dead-letter';
END $$;
SET ROLE notify_untrusted;
DO $$ BEGIN
 BEGIN PERFORM notify.replay('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000002',0,1); RAISE EXCEPTION 'untrusted read'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
 BEGIN PERFORM 1 FROM notify.event; RAISE EXCEPTION 'untrusted table read'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
 RAISE NOTICE 'PASS untrusted role denied';
END $$;
RESET ROLE;
