# Disposable fixture only. Sourced after delivery-consent.sh; applies migration 005.
lt=00000000-0000-0000-0000-000000000800
lr=00000000-0000-0000-0000-000000000801
lp=00000000-0000-0000-0000-000000000802
psql -c "INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$lt',true FROM pg_roles WHERE rolname IN ('fixture_worker_a','fixture_worker_b')" >/dev/null
state() { psql -Atc "SELECT state||':'||attempts FROM notify.outbox WHERE event_id='$1'"; }
# Reproduce the defect: without consent the old path spends every attempt and kills the event.
burned=$(psql -Atc "SELECT event_id FROM notify.publish('$lt','$lr','$lp','burned','alerts/security','{}')")
for i in 1 2 3 4 5; do
 [[ "$(as_role fixture_worker_a "SELECT event_id||':'||generation FROM notify_access.claim('$lt',30)")" == "$burned:$i" ]]
 [[ "$(as_role fixture_worker_a "SELECT notify_access.finish('$lt','$lr','$burned',$i,false,1)")" == t ]]
 psql -c "UPDATE notify.outbox SET due_at=clock_timestamp() WHERE event_id='$burned' AND state='pending'" >/dev/null
done
[[ "$(state "$burned")" == dead:5 ]]
echo 'PASS baseline defect reproduced: legacy claim kills an event that never had delivery consent'
inflight=$(psql -Atc "SELECT event_id FROM notify.publish('$lt','$lr','$lp','inflight','alerts/security','{}')")
[[ "$(as_role fixture_worker_a "SELECT event_id||':'||generation FROM notify_access.claim('$lt',30)")" == "$inflight:1" ]]
# An unexpected dependent object blocks the whole migration; nothing is partly applied.
psql -c "CREATE VIEW public.fixture_dependent AS SELECT * FROM notify_access.claim('$lt',30)" >/dev/null
if psql < storage/postgres/005-retire-legacy-claim.sql > "$tmp/retire-blocked" 2>&1; then echo 'FAILED dependent object ignored'; exit 1; fi
grep -q 'depends on function notify_access.claim' "$tmp/retire-blocked"
[[ "$(psql -Atc "SELECT to_regprocedure('notify_access.claim(uuid,integer)') IS NOT NULL AND has_function_privilege('notify_access_owner','notify.claim(uuid,integer)','EXECUTE')")" == t ]]
psql -c "DROP VIEW public.fixture_dependent" >/dev/null
before=$(psql -Atc "SELECT md5(string_agg(o::text,'|' ORDER BY event_id)) FROM notify.outbox o")
psql < storage/postgres/005-retire-legacy-claim.sql
[[ "$(psql -Atc "SELECT md5(string_agg(o::text,'|' ORDER BY event_id)) FROM notify.outbox o")" == "$before" ]]
echo 'PASS migration 005 is atomic, refuses unknown dependents and leaves every outbox row unchanged'
[[ "$(psql -Atc "SELECT to_regprocedure('notify_access.claim(uuid,integer)') IS NULL")" == t ]]
for role in notify_access_owner notify_worker fixture_worker_a fixture_worker_b; do
 [[ "$(psql -Atc "SELECT has_function_privilege('$role','notify.claim(uuid,integer)','EXECUTE')")" == f ]]
done
deny fixture_worker_a "PERFORM * FROM notify.claim('$lt',30)"
if as_role fixture_worker_a "SELECT * FROM notify_access.claim('$lt',30)" > "$tmp/legacy-call" 2>&1; then echo 'FAILED legacy claim callable'; exit 1; fi
grep -q 'does not exist' "$tmp/legacy-call"
echo 'PASS no runtime or definer role can claim without the consent check'
[[ "$(as_role fixture_worker_a "SELECT notify_access.finish('$lt','$lr','$inflight',1,true,0)")" == t ]]
[[ "$(state "$inflight")" == dispatched:1 ]]
echo 'PASS lease taken before the migration can still be completed by its owner'
# Held events now keep all attempts until consent exists, then deliver normally.
held=$(psql -Atc "SELECT event_id FROM notify.publish('$lt','$lr','$lp','held','alerts/security','{}')")
for i in 1 2 3 4 5 6; do [[ -z "$(as_role fixture_worker_a "SELECT * FROM notify_access.claim_delivery('$lt',30)")" ]]; done
[[ "$(state "$held")" == pending:0 ]]
psql -c "INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) SELECT '$lt','$lr','$lp','alerts/security',true,created_at FROM notify.event WHERE event_id='$held'" >/dev/null
[[ "$(as_role fixture_worker_b "SELECT event_id||':'||generation||':'||attempts FROM notify_access.claim_delivery('$lt',30)")" == "$held:1:1" ]]
echo 'PASS held event keeps its full retry budget and is claimable once consent covers it'
echo 'LEGACY_CLAIM_RETIREMENT_FIXTURE_PASSED'
