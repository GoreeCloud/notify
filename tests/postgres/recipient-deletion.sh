# Disposable fixture only. Sourced after the earlier fixtures; applies migration 009.
gt=00000000-0000-0000-0000-000000000880
gr=00000000-0000-0000-0000-000000000881
gx=00000000-0000-0000-0000-000000000889
gp=00000000-0000-0000-0000-000000000102
before=$(snapshot)
psql < storage/postgres/009-recipient-deletion.sql
[[ "$(snapshot)" == "$before" ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.read_grant WHERE delete_events")" == 0 ]]
echo 'PASS migration 009 changes no consent, event or outbox row and lets nobody delete'
psql >/dev/null <<SQL
CREATE ROLE fixture_deleter LOGIN IN ROLE notify_recipient;
INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,delete_events,manage_consent)
 SELECT oid,rolname,'$gt','$gr',true,rolname='fixture_deleter',rolname<>'fixture_deleter' FROM pg_roles WHERE rolname IN ('fixture_deleter','fixture_viewer');
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$gt',true FROM pg_roles WHERE rolname='fixture_worker_b';
INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent)
 SELECT oid,rolname,'$gt',v.r::uuid,'alerts/security','$gp',true,true FROM pg_roles CROSS JOIN (VALUES ('$gr'),('$gx')) v(r) WHERE rolname='fixture_publisher';
INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) VALUES('$gt','$gr','$gp','alerts/security',true,clock_timestamp());
SQL
gpub() { as_role fixture_publisher "SELECT event_id||':'||seq||':'||created FROM notify_access.publish('$gt','${2:-$gr}','$1','alerts/security','{\"m\":\"${3:-$1}\"}')"; }
gdel() { local IFS=,; as_role fixture_deleter "SELECT notify_access.delete_events('$gt','$gr','{$*}')"; }
gone() { [[ "$(psql -Atc "SELECT (SELECT count(*) FROM notify.event WHERE event_id='$1')+(SELECT count(*) FROM notify.outbox WHERE event_id='$1')")" == 0 ]]; }
one=$(gpub one); two=$(gpub two); three=$(gpub three); foreign=$(gpub foreign $gx)
for role in fixture_viewer fixture_manager fixture_publisher fixture_worker_b fixture_nogrant; do deny "$role" "PERFORM notify_access.delete_events('$gt','$gr','{${one%%:*}}')"; done
deny fixture_deleter "PERFORM notify_access.delete_events('$gt','$gx','{${foreign%%:*}}')"
deny fixture_deleter "PERFORM notify_access.delete_events('$gx','$gr','{${one%%:*}}')"
deny fixture_deleter "DELETE FROM notify.event"; deny fixture_deleter "PERFORM * FROM notify.deleted_event"
deny fixture_deleter "PERFORM * FROM notify_access.set_delivery_consent('$gt','$gr','$gp','alerts/security',false)"
many=$(psql -Atc "SELECT string_agg(gen_random_uuid()::text,',') FROM generate_series(1,101)")
for ids in "'{}'" "NULL" "'{NULL}'" "'{{${one%%:*}}}'" "'{$many}'"; do
 if as_role fixture_deleter "SELECT notify_access.delete_events('$gt','$gr',$ids)" > "$tmp/g-invalid" 2>&1; then echo 'FAILED deletion bounds'; exit 1; fi
 grep -q 'invalid deletion' "$tmp/g-invalid"
done
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='$gt'")" == 4 ]]
echo 'PASS only an explicit deleter for the exact recipient can delete, within fixed bounds'
[[ "$(gdel "${two%%:*}" "${foreign%%:*}" "$gx" "${two%%:*}")" == 1 ]]
gone "${two%%:*}"; [[ "$(gdel "${two%%:*}")" == 0 ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE event_id='${foreign%%:*}'")" == 1 ]]
[[ "$(as_role fixture_viewer "SELECT string_agg(seq::text,',' ORDER BY seq) FROM notify_access.replay('$gt','$gr',0,10)")" == 1,3 ]]
echo 'PASS deletes only the named own notifications, ignores others and repeats safely'
[[ "$(gpub two)" == "${two%:*}:false" ]]
[[ "$(gpub two "$gr" changed)" == "${two%:*}:false" ]]
gone "${two%%:*}"
four=$(gpub four); [[ "$four" == *:4:true ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.deleted_event d WHERE tenant='$gt' AND NOT EXISTS (SELECT 1 FROM regexp_matches(d::text,'two|alerts') m)")" == 1 ]]
echo 'PASS a publisher retry cannot restore a deleted notification; no number is reused and no content is kept'
# Deleting stops pending delivery, a held lease and a release already under way.
gclaim() { as_role fixture_worker_b "SELECT event_id||':'||generation FROM notify_access.claim_delivery('$gt',30)"; }
gprep() { echo "SELECT payload->>'m' FROM notify_access.prepare_delivery('$gt','$gr','$1',1)"; }
[[ "$(gdel "${three%%:*}" "${four%%:*}")" == 2 ]]
[[ "$(gclaim)" == "${one%%:*}:1" ]]; [[ -z "$(gclaim)" ]]
[[ "$(gdel "${one%%:*}")" == 1 ]]
[[ -z "$(as_role fixture_worker_b "$(gprep "${one%%:*}")")" ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$gt','$gr','${one%%:*}',1,true,0)")" == f ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$gt','$gr','${one%%:*}',1,false,5)")" == f ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.release_delivery('$gt','$gr','${one%%:*}',1)")" == f ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM notify_access.claim_delivery('$gt',30,ARRAY['$gr']::uuid[])")" ]]
gone "${one%%:*}"
race=$(gpub race); [[ "$(gclaim)" == "${race%%:*}:1" ]]
as_role fixture_worker_b "BEGIN; $(gprep "${race%%:*}"); SELECT pg_sleep(2); COMMIT;" > "$tmp/g-admitted" & a=$!
waitfor "$(sleeping fixture_worker_b)"
gdel "${race%%:*}" > "$tmp/g-delete" & b=$!
waitfor "$(blockedq fixture_deleter)"; wait "$a"; wait "$b"
grep -qx race "$tmp/g-admitted"; grep -qx 1 "$tmp/g-delete"; gone "${race%%:*}"
late=$(gpub late); [[ "$(gclaim)" == "${late%%:*}:1" ]]
as_role fixture_deleter "BEGIN; SELECT notify_access.delete_events('$gt','$gr','{${late%%:*}}'); SELECT pg_sleep(2); COMMIT;" >/dev/null & a=$!
waitfor "$(sleeping fixture_deleter)"
as_role fixture_worker_b "$(gprep "${late%%:*}")" > "$tmp/g-denied" & b=$!
waitfor "$(blockedq fixture_worker_b)"; wait "$a"; wait "$b"
[[ ! -s "$tmp/g-denied" ]]
echo 'PASS deletion stops delivery in every state and wins once committed'
retry=$(gpub retry)
as_role fixture_deleter "BEGIN; SELECT notify_access.delete_events('$gt','$gr','{${retry%%:*}}'); SELECT pg_sleep(2); COMMIT;" >/dev/null & a=$!
waitfor "$(sleeping fixture_deleter)"
gpub retry > "$tmp/g-retry" & b=$!
waitfor "$(blockedq fixture_publisher)"; wait "$a"; wait "$b"
[[ "$(cat "$tmp/g-retry")" == "${retry%:*}:false" ]]; gone "${retry%%:*}"
echo 'PASS a retry during deletion waits and does not recreate the notification'
psql -c "UPDATE notify_access.read_grant SET active=false WHERE role_name='fixture_deleter'" >/dev/null
deny fixture_deleter "PERFORM notify_access.delete_events('$gt','$gr','{$gx}')"
echo 'RECIPIENT_DELETION_FIXTURE_PASSED'
