# Disposable fixture only. Sourced after the earlier fixtures; applies migration 011.
qt=00000000-0000-0000-0000-000000000890
qr=00000000-0000-0000-0000-000000000891
qo=00000000-0000-0000-0000-000000000899
qp=00000000-0000-0000-0000-000000000892
qrows() { psql -Atc "SELECT (SELECT md5(string_agg(concat_ws(',',event_id,state,attempts,generation,due_at,lease_until,lease_actor),'|' ORDER BY event_id)) FROM notify.outbox)||(SELECT md5(string_agg(e::text,'|' ORDER BY event_id)) FROM notify.event e)||(SELECT md5(string_agg(h::text,'|' ORDER BY change_id)) FROM notify_access.delivery_consent_history h)||(SELECT md5(string_agg(d::text,'|' ORDER BY event_id)) FROM notify.deleted_event d)"; }
before=$(qrows)
psql < storage/postgres/011-retention-cleanup.sql
[[ "$(qrows)" == "$before" ]]
[[ "$(psql -Atc "SELECT count(*)>0 AND bool_and(finished_at>clock_timestamp()-interval '5 minutes') FROM notify.outbox WHERE state IN ('dispatched','expired','dead')")" == t ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.worker_grant WHERE purge")" == 0 ]]
echo 'PASS migration 011 removes nothing, starts old finished rows at zero age and lets nobody clean up'
psql >/dev/null <<SQL
CREATE ROLE fixture_cleaner LOGIN IN ROLE notify_worker;
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active,purge)
 SELECT oid,rolname,t::uuid,true,rolname='fixture_cleaner' FROM pg_roles CROSS JOIN (VALUES ('$qt'),('$qo')) v(t)
 WHERE rolname IN ('fixture_cleaner','fixture_worker_b') AND NOT (rolname='fixture_cleaner' AND t='$qo');
INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) VALUES('$qt','$qr','$qp','alerts/ok',true,clock_timestamp()-interval '3 years');
SQL
qstate() { psql -Atc "SELECT state||':'||attempts FROM notify.outbox WHERE event_id='$1'"; }
qpub() { psql -Atc "SELECT event_id FROM notify.publish('${3:-$qt}','$qr','$qp','$1','$2','{}')"; }
finish_age() { psql -Atc "SELECT finished_at IS NOT NULL AND finished_at>clock_timestamp()-interval '1 minute' FROM notify.outbox WHERE event_id='$1'"; }
age() { psql -c "UPDATE notify.outbox SET finished_at=clock_timestamp()-interval '$2' WHERE event_id='$1'" >/dev/null; }
purge() { as_role "${3:-fixture_cleaner}" "SELECT concat_ws(',',delivered,expired,failed,consent_history,deletion_records) FROM notify_access.purge_records('$qt',$1,$2)"; }
exists_() { psql -Atc "SELECT count(*) FROM notify.outbox WHERE event_id='$1'"; }
# Every real path to a final state records its finish time.
sent=$(qpub sent alerts/ok); as_role fixture_worker_b "SELECT * FROM notify_access.claim_delivery('$qt',30)" >/dev/null
[[ "$(finish_age "$sent")" == f ]]
as_role fixture_worker_b "SELECT notify_access.finish('$qt','$qr','$sent',1,true,3600)" >/dev/null; [[ "$(finish_age "$sent")" == t ]]
failed=$(qpub failed alerts/ok); as_role fixture_worker_b "SELECT * FROM notify_access.claim_delivery('$qt',30)" >/dev/null
psql -c "UPDATE notify.outbox SET attempts=5 WHERE event_id='$failed'" >/dev/null
as_role fixture_worker_b "SELECT notify_access.finish('$qt','$qr','$failed',1,false,5)" >/dev/null; [[ "$(qstate "$failed") $(finish_age "$failed")" == 'dead:5 t' ]]
reaped=$(qpub reaped alerts/ok); as_role fixture_worker_b "SELECT * FROM notify_access.claim_delivery('$qt',30)" >/dev/null
psql -c "UPDATE notify.outbox SET attempts=5,lease_until=clock_timestamp()-interval '1 second' WHERE event_id='$reaped'" >/dev/null
as_role fixture_worker_b "SELECT notify_access.reap('$qt',10)" >/dev/null; [[ "$(finish_age "$reaped")" == t ]]
held=$(qpub held alerts/none)
psql -c "UPDATE notify.event SET created_at=clock_timestamp()-interval '200 days' WHERE event_id='$held'; UPDATE notify.outbox SET due_at=clock_timestamp()-interval '200 days' WHERE event_id='$held'" >/dev/null
as_role fixture_worker_b "SELECT notify_access.expire_held('$qt',86400,10)" >/dev/null; [[ "$(qstate "$held") $(finish_age "$held")" == 'expired:0 t' ]]
echo 'PASS delivery, failure, reaping and expiry all record when they finished'
for role in fixture_worker_b fixture_publisher fixture_viewer fixture_nogrant; do deny "$role" "PERFORM * FROM notify_access.purge_records('$qt',10,false)"; deny "$role" "PERFORM * FROM notify_access.purge_records('$qt',10,true)"; done
deny fixture_cleaner "PERFORM * FROM notify_access.purge_records('$qo',10,true)"
deny fixture_cleaner "DELETE FROM notify.outbox"; deny fixture_cleaner "DELETE FROM notify_access.delivery_consent_history"
for args in "0,true" "1001,true" "NULL,true" "10,NULL"; do
 if as_role fixture_cleaner "SELECT * FROM notify_access.purge_records('$qt',$args)" > "$tmp/q-invalid" 2>&1; then echo 'FAILED cleanup bounds'; exit 1; fi
 grep -q 'invalid cleanup request' "$tmp/q-invalid"
done
echo 'PASS only an explicit cleaner for the tenant can count or remove records'
# Just inside each period: nothing is due.
age "$sent" '29 days 23 hours'; age "$held" '29 days 23 hours'; age "$failed" '89 days 23 hours'; age "$reaped" '89 days 23 hours'
psql >/dev/null <<SQL
DELETE FROM notify_access.delivery_consent_history WHERE tenant='$qt';
INSERT INTO notify_access.delivery_consent_history(tenant,recipient,publisher,topic,action,allow_since,actor_name,changed_at)
 SELECT '$qt','$qr','$qp',v.topic,v.act,clock_timestamp(),'fixture',clock_timestamp()-v.age::interval FROM (VALUES
 ('alerts/ok','enabled','729 days'),('alerts/ok','disabled','400 days'),('alerts/ok','enabled','10 days'),('alerts/old','disabled','1500 days')) v(topic,act,age);
INSERT INTO notify.deleted_event(tenant,recipient,publisher,key_hash,event_id,seq,deleted_at) VALUES
 ('$qt','$qr','$qp',sha256('a'),gen_random_uuid(),1000,clock_timestamp()-interval '89 days 23 hours'),('$qt','$qr','$qp',sha256('b'),gen_random_uuid(),1001,clock_timestamp());
SQL
[[ "$(purge 1000 false)" == 0,0,0,0,0 ]]; [[ "$(purge 1000 true)" == 0,0,0,0,0 ]]
# Just past each period.
age "$sent" '30 days 1 hour'; age "$held" '30 days 1 hour'; age "$failed" '90 days 1 hour'; age "$reaped" '90 days 1 hour'
fresh=$(qpub fresh alerts/ok)
elsewhere=$(qpub elsewhere alerts/ok $qo); psql -c "UPDATE notify.outbox SET state='dispatched' WHERE event_id='$elsewhere'" >/dev/null; age "$elsewhere" '900 days'
psql -c "UPDATE notify_access.delivery_consent_history SET changed_at=changed_at-interval '5 days' WHERE tenant='$qt'; UPDATE notify.deleted_event SET deleted_at=deleted_at-interval '2 hours' WHERE tenant='$qt'" >/dev/null
before=$(qrows)
[[ "$(purge 1 false)" == 1,1,2,1,1 ]]; [[ "$(qrows)" == "$before" ]]
echo 'PASS periods are exact to the hour; counting reports everything due and removes nothing'
events=$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='$qt'")
[[ "$(purge 1 true)" == 1,1,1,1,1 ]]; [[ "$(purge 1000 true)" == 0,0,1,0,0 ]]; [[ "$(purge 1000 true)" == 0,0,0,0,0 ]]
for e in "$sent" "$held" "$failed" "$reaped"; do [[ "$(exists_ "$e")" == 0 ]]; done
[[ "$(exists_ "$fresh") $(exists_ "$elsewhere")" == '1 1' ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='$qt'")" == "$events" ]]
[[ "$(psql -Atc "SELECT string_agg(topic||':'||action,',' ORDER BY change_id) FROM notify_access.delivery_consent_history WHERE tenant='$qt'")" == 'alerts/ok:disabled,alerts/ok:enabled,alerts/old:disabled' ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.deleted_event WHERE tenant='$qt'")" == 1 ]]
echo 'PASS cleanup works in batches, keeps every inbox event, unfinished work, other tenants and the latest consent entry however old'
# A notification whose delivery record is gone is neither delivered again nor duplicated.
[[ "$(qpub sent alerts/ok)" == "$sent" ]]; [[ "$(exists_ "$sent")" == 0 ]]
[[ "$(as_role fixture_worker_b "SELECT event_id FROM notify_access.claim_delivery('$qt',30)")" == "$fresh" ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM notify_access.claim_delivery('$qt',30)")" ]]
psql -c "INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,delete_events) SELECT oid,rolname,'$qt','$qr',true,true FROM pg_roles WHERE rolname='fixture_viewer'" >/dev/null
[[ "$(as_role fixture_viewer "SELECT count(*) FROM notify_access.replay('$qt','$qr',0,100) WHERE event_id='$sent'")" == 1 ]]
[[ "$(as_role fixture_viewer "SELECT notify_access.delete_events('$qt','$qr','{$sent}')")" == 1 ]]
echo 'PASS a cleaned notification stays readable and deletable, and a publisher retry does not deliver it again'
# Cleanup skips a row someone is using, and a second cleanup waits for the first.
b1=$(qpub b1 alerts/none); b2=$(qpub b2 alerts/none)
psql -c "UPDATE notify.outbox SET state='expired' WHERE event_id IN ('$b1','$b2')" >/dev/null; age "$b1" '40 days'; age "$b2" '41 days'
as_role fixture_viewer "BEGIN; SELECT notify_access.delete_events('$qt','$qr','{$b2}'); SELECT pg_sleep(2); COMMIT;" >/dev/null & a=$!
waitfor "$(sleeping fixture_viewer)"
[[ "$(purge 1000 true)" == 0,1,0,0,0 ]]; wait "$a"; [[ "$(exists_ "$b1") $(exists_ "$b2")" == '0 0' ]]
b3=$(qpub b3 alerts/none); psql -c "UPDATE notify.outbox SET state='expired' WHERE event_id='$b3'" >/dev/null; age "$b3" '40 days'
as_role fixture_cleaner "BEGIN; SELECT * FROM notify_access.purge_records('$qt',10,true); SELECT pg_sleep(2); COMMIT;" >/dev/null & a=$!
waitfor "$(sleeping fixture_cleaner)"
purge 10 true > "$tmp/q-second" & b=$!
waitfor "$(blockedq fixture_cleaner)"; wait "$a"; wait "$b"; grep -qx 0,0,0,0,0 "$tmp/q-second"
echo 'PASS cleanup never waits on a recipient, and two cleanups do not overlap'
echo 'RETENTION_CLEANUP_FIXTURE_PASSED'
