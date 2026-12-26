# Sourced by run.sh within the disposable fixture, after crash recovery.
psql < storage/postgres/002-access.sql
. tests/postgres/invariants-upgrade.sh
psql < tests/postgres/access-setup.sql
as_role() { docker exec -i "$cid" psql -X -v ON_ERROR_STOP=1 -U "$1" -d notify_fixture -Atc "$2"; }
deny() {
 local role="$1" query="$2"
 if as_role "$role" "DO \$\$ BEGIN BEGIN $query; RAISE EXCEPTION 'expected denial'; EXCEPTION WHEN insufficient_privilege THEN NULL; END; END \$\$;" >/dev/null; then :; else echo "FAILED denial: $role"; exit 1; fi
}
tenant=00000000-0000-0000-0000-000000000100
recipient=00000000-0000-0000-0000-000000000101
other=00000000-0000-0000-0000-000000000199
publisher=00000000-0000-0000-0000-000000000102
pub="notify_access.publish('$tenant','$recipient','key','alerts/security','{}')"
id=$(as_role fixture_publisher "SELECT event_id FROM $pub")
[[ "$(as_role fixture_publisher "SELECT event_id FROM $pub")" == "$id" ]]
[[ "$(psql -Atc "SELECT publisher FROM notify.event WHERE event_id='$id'")" == "$publisher" ]]
[[ "$(as_role fixture_reader "SELECT event_id FROM notify_access.replay('$tenant','$recipient',0,10)")" == "$id" ]]
deny fixture_publisher "PERFORM * FROM notify_access.replay('$tenant','$recipient',0,10)"
deny fixture_reader "PERFORM * FROM $pub"
deny fixture_worker_a "PERFORM * FROM $pub"
deny fixture_nogrant "PERFORM * FROM $pub"
deny fixture_nogrant "PERFORM * FROM notify_access.replay('$tenant','$recipient',0,10)"
deny fixture_nogrant "PERFORM * FROM notify_access.claim('$tenant',30)"
deny fixture_publisher "PERFORM * FROM notify_access.publish('$other','$recipient','key','alerts/security','{}')"
deny fixture_publisher "PERFORM * FROM notify_access.publish('$tenant','$other','key','alerts/security','{}')"
deny fixture_publisher "PERFORM * FROM notify_access.publish('$tenant','$recipient','key','alerts/security/child','{}')"
deny fixture_reader "PERFORM * FROM notify_access.replay('$tenant','$other',0,10)"
deny fixture_reader "PERFORM * FROM notify_access.replay('$other','$recipient',0,10)"
deny fixture_worker_a "PERFORM * FROM notify_access.claim('$other',30)"
deny fixture_worker_a "PERFORM notify_access.reap('$other',1)"
for role in fixture_publisher fixture_reader fixture_worker_a fixture_nogrant; do
 deny "$role" "PERFORM * FROM notify.event"
 deny "$role" "PERFORM * FROM notify_access.publish_grant"
 deny "$role" "UPDATE notify_access.publish_grant SET consent=true"
 deny "$role" "PERFORM * FROM notify.publish('$tenant','$recipient','$publisher','bypass','alerts/security','{}')"
 deny "$role" "PERFORM * FROM notify.claim('$tenant',30)"
done
# Session-user identity cannot be forged with application_name or custom GUC.
deny fixture_nogrant "PERFORM set_config('notify.actor','$publisher',true); PERFORM * FROM $pub"
deny fixture_nogrant "PERFORM set_config('role','fixture_publisher',true)"
# Revoked or absent consent prevents even an idempotent read of the prior publication.
psql -c "UPDATE notify_access.publish_grant SET consent=false WHERE tenant='$tenant'" >/dev/null
deny fixture_publisher "PERFORM * FROM $pub"
psql -c "UPDATE notify_access.publish_grant SET consent=true WHERE tenant='$tenant'" >/dev/null
claim=$(as_role fixture_worker_a "SELECT event_id||':'||generation FROM notify_access.claim('$tenant',30)")
[[ "$claim" == "$id:1" ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$tenant','$recipient','$id',1,true,0)")" == f ]]
psql -c "UPDATE notify_access.worker_grant SET active=false WHERE role_name='fixture_worker_a'" >/dev/null
deny fixture_worker_a "PERFORM notify_access.finish('$tenant','$recipient','$id',1,true,0)"
psql -c "UPDATE notify.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE event_id='$id'" >/dev/null
[[ "$(as_role fixture_worker_b "SELECT event_id||':'||generation FROM notify_access.claim('$tenant',30)")" == "$id:2" ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$tenant','$recipient','$id',1,true,0)")" == f ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$tenant','$recipient','$id',2,true,0)")" == t ]]
psql -c "UPDATE notify_access.read_grant SET active=false WHERE tenant='$tenant'" >/dev/null
deny fixture_reader "PERFORM * FROM notify_access.replay('$tenant','$recipient',0,10)"
echo 'PASS restricted logins, explicit grant/consent, cross-scope denial, role spoof denial, worker ownership and revocation'
# Revocation ordering: admin holds the grant row, publisher blocks until revocation commits.
psql -Atc "BEGIN; UPDATE notify_access.publish_grant SET active=false WHERE tenant='$tenant'; SELECT pg_sleep(3); COMMIT;" > "$tmp/revoke" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='PgSleep' AND query LIKE '%UPDATE notify_access.publish_grant SET active=false%'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
as_role fixture_publisher "SELECT * FROM notify_access.publish('$tenant','$recipient','after-revoke','alerts/security','{}')" > "$tmp/denied" 2>&1 & b=$!
blocked=0
for i in {1..20}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE usename='fixture_publisher' AND cardinality(pg_blocking_pids(pid))>0")" == 1 ]]; then blocked=1;break;fi
 sleep .1
done
[[ "$blocked" == 1 ]]
wait "$a"
if wait "$b"; then echo 'FAILED revocation race'; exit 1; fi
grep -q 'publication denied' "$tmp/denied"
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='$tenant'")" == 1 ]]
echo 'PASS actual revocation-first lock race; no unauthorized publication'
# Reverse ordering: an already-admitted publication holds the grant through commit.
psql -c "UPDATE notify_access.publish_grant SET active=true WHERE tenant='$tenant'" >/dev/null
as_role fixture_publisher "BEGIN; SELECT event_id FROM notify_access.publish('$tenant','$recipient','admitted-first','alerts/security','{}'); SELECT pg_sleep(3); COMMIT;" > "$tmp/admitted" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE usename='fixture_publisher' AND wait_event='PgSleep'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
psql -Atc "UPDATE notify_access.publish_grant SET active=false WHERE tenant='$tenant'" > "$tmp/revoke-second" & b=$!
blocked=0
for i in {1..20}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND cardinality(pg_blocking_pids(pid))>0 AND query LIKE '%UPDATE notify_access.publish_grant SET active=false%'")" == 1 ]]; then blocked=1;break;fi
 sleep .1
done
[[ "$blocked" == 1 ]]
wait "$a";wait "$b"
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='$tenant'")" == 2 ]]
deny fixture_publisher "PERFORM * FROM notify_access.publish('$tenant','$recipient','not-admitted','alerts/security','{}')"
echo 'PASS publication-first lock race; admitted publication commits before revocation'
# A recreated role with the same name must not inherit obsolete grants.
psql -c "UPDATE notify_access.publish_grant SET active=true WHERE tenant='$tenant'; DROP ROLE fixture_publisher; CREATE ROLE fixture_publisher LOGIN IN ROLE notify_publisher;" >/dev/null
deny fixture_publisher "PERFORM * FROM $pub"
echo 'PASS recreated role cannot inherit obsolete grant'
echo 'POSTGRES_ACCESS_FIXTURE_PASSED'
. tests/postgres/delivery-consent.sh
. tests/postgres/legacy-claim.sh
. tests/postgres/recipient-consent.sh
. tests/postgres/connected-delivery.sh
. tests/postgres/held-expiry.sh
. tests/postgres/devices.sh
. tests/postgres/recipient-deletion.sh
. tests/postgres/retention-cleanup.sh
. tests/postgres/quiet-hours.sh
. tests/postgres/test-alert.sh
