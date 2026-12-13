# Disposable fixture only; uses authenticated restricted login sessions.
psql < storage/postgres/004-delivery-consent.sql
dt=00000000-0000-0000-0000-000000000500
dr=00000000-0000-0000-0000-000000000501
dp=00000000-0000-0000-0000-000000000502
dx=00000000-0000-0000-0000-000000000503
dy=00000000-0000-0000-0000-000000000504
psql -c "INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$dt',true FROM pg_roles WHERE rolname IN ('fixture_worker_a','fixture_worker_b')" >/dev/null
deliver_claim="notify_access.claim_delivery('$dt',30)"
legacy=$(psql -Atc "SELECT event_id FROM notify.publish('$dt','$dr','$dp','legacy','alerts/security','{}')")
[[ -z "$(as_role fixture_worker_a "SELECT * FROM $deliver_claim")" ]]
[[ "$(psql -Atc "SELECT attempts FROM notify.outbox WHERE event_id='$legacy'")" == 0 ]]
psql -c "INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,allow_since) VALUES('$dt','$dr','$dp','alerts/security',clock_timestamp())" >/dev/null
blocked_event=$(psql -Atc "SELECT event_id FROM notify.publish('$dt','$dr','$dp','eligible','alerts/security','{\"message\":\"synthetic\"}')")
[[ -z "$(as_role fixture_worker_a "SELECT * FROM $deliver_claim")" ]]
psql -c "UPDATE notify_access.delivery_consent SET enabled=true WHERE tenant='$dt'" >/dev/null
wrong_topic=$(psql -Atc "SELECT event_id FROM notify.publish('$dt','$dr','$dp','topic','alerts/security/child','{}')")
wrong_publisher=$(psql -Atc "SELECT event_id FROM notify.publish('$dt','$dr','$dx','publisher','alerts/security','{}')")
wrong_recipient=$(psql -Atc "SELECT event_id FROM notify.publish('$dt','$dy','$dp','recipient','alerts/security','{}')")
[[ "$(as_role fixture_worker_a "SELECT event_id||':'||generation FROM $deliver_claim")" == "$blocked_event:1" ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM $deliver_claim")" ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.outbox WHERE event_id IN ('$legacy','$wrong_topic','$wrong_publisher','$wrong_recipient') AND attempts=0 AND state='pending'")" == 4 ]]
echo 'PASS deny-by-default, exact publisher/recipient/topic and explicit consent start, no attempts spent on held events'
prepare="notify_access.prepare_delivery('$dt','$dr','$blocked_event',1)"
[[ "$(as_role fixture_worker_a "SELECT payload->>'message' FROM $prepare")" == synthetic ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM $prepare")" ]]
[[ -z "$(as_role fixture_worker_a "SELECT * FROM notify_access.prepare_delivery('$dt','$dy','$blocked_event',1)")" ]]
[[ -z "$(as_role fixture_worker_a "SELECT * FROM notify_access.prepare_delivery('$dt','$dr','$blocked_event',2)")" ]]
deny fixture_nogrant "PERFORM * FROM $prepare"
deny fixture_publisher "PERFORM * FROM $prepare"
deny fixture_reader "PERFORM * FROM $prepare"
deny fixture_worker_a "PERFORM * FROM notify_access.delivery_consent"
deny fixture_worker_a "UPDATE notify_access.delivery_consent SET enabled=true"
deny fixture_worker_a "PERFORM * FROM notify.event"
psql -c "UPDATE notify_access.worker_grant SET active=false WHERE role_name='fixture_worker_a' AND tenant='$dt'" >/dev/null
deny fixture_worker_a "PERFORM * FROM $prepare"
psql -c "UPDATE notify_access.worker_grant SET active=true WHERE role_name='fixture_worker_a' AND tenant='$dt'" >/dev/null
echo 'PASS payload requires exact unexpired owned generation and active worker grant; runtime cannot alter consent or read raw tables'
# Revocation wins before payload preparation: observe actual blocking.
psql -Atc "BEGIN; UPDATE notify_access.delivery_consent SET enabled=false WHERE tenant='$dt'; SELECT pg_sleep(3); COMMIT;" > "$tmp/delivery-revoke" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='PgSleep' AND query LIKE '%UPDATE notify_access.delivery_consent SET enabled=false%'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
as_role fixture_worker_a "SELECT payload FROM $prepare" > "$tmp/delivery-denied" & b=$!
blocked=0
for i in {1..20}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE usename='fixture_worker_a' AND cardinality(pg_blocking_pids(pid))>0")" == 1 ]]; then blocked=1;break;fi
 sleep .1
done
[[ "$blocked" == 1 ]]
wait "$a";wait "$b"
[[ ! -s "$tmp/delivery-denied" ]]
echo 'PASS revocation-first race: payload preparation blocks then returns no content'
psql -c "UPDATE notify_access.delivery_consent SET enabled=true WHERE tenant='$dt'" >/dev/null
# Reverse ordering: already admitted payload handoff holds the consent row until commit.
as_role fixture_worker_a "BEGIN; SELECT payload->>'message' FROM $prepare; SELECT pg_sleep(3); COMMIT;" > "$tmp/delivery-admitted" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE usename='fixture_worker_a' AND wait_event='PgSleep'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
psql -Atc "UPDATE notify_access.delivery_consent SET enabled=false WHERE tenant='$dt'" > "$tmp/delivery-revoke-second" & b=$!
blocked=0
for i in {1..20}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND cardinality(pg_blocking_pids(pid))>0 AND query LIKE '%UPDATE notify_access.delivery_consent SET enabled=false%'")" == 1 ]]; then blocked=1;break;fi
 sleep .1
done
[[ "$blocked" == 1 ]]
wait "$a";wait "$b"
grep -qx synthetic "$tmp/delivery-admitted"
[[ -z "$(as_role fixture_worker_a "SELECT * FROM $prepare")" ]]
echo 'PASS preparation-first race: admitted transaction completes; later preparation denied'
# Expired lease is never returned, even after consent is restored.
psql -c "UPDATE notify.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE event_id='$blocked_event'; UPDATE notify_access.delivery_consent SET enabled=true WHERE tenant='$dt'" >/dev/null
[[ -z "$(as_role fixture_worker_a "SELECT * FROM $prepare")" ]]
[[ "$(as_role fixture_worker_b "SELECT event_id||':'||generation FROM $deliver_claim")" == "$blocked_event:2" ]]
[[ -z "$(as_role fixture_worker_a "SELECT * FROM $prepare")" ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM $prepare")" ]]
[[ "$(as_role fixture_worker_b "SELECT payload->>'message' FROM notify_access.prepare_delivery('$dt','$dr','$blocked_event',2)")" == synthetic ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$dt','$dr','$blocked_event',2,true,0)")" == t ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM notify_access.prepare_delivery('$dt','$dr','$blocked_event',2)")" ]]
echo 'PASS expiry, lease recovery, stale generation and terminal payload denial'
# Actual locked consent row is skipped at claim; no attempt used until it unlocks.
new_event=$(psql -Atc "SELECT event_id FROM notify.publish('$dt','$dr','$dp','concurrent','alerts/security','{}')")
psql -Atc "BEGIN; SELECT 1 FROM notify_access.delivery_consent WHERE tenant='$dt' FOR UPDATE; SELECT pg_sleep(3); COMMIT;" > "$tmp/consent-locked" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='PgSleep' AND query LIKE '%delivery_consent WHERE tenant=%FOR UPDATE%'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
[[ -z "$(as_role fixture_worker_a "SELECT * FROM $deliver_claim")" ]]
[[ "$(psql -Atc "SELECT attempts FROM notify.outbox WHERE event_id='$new_event'")" == 0 ]]
wait "$a"
as_role fixture_worker_a "SELECT event_id FROM $deliver_claim" > "$tmp/delivery-claim-a" & a=$!
as_role fixture_worker_b "SELECT event_id FROM $deliver_claim" > "$tmp/delivery-claim-b" & b=$!
wait "$a";wait "$b"
[[ "$(cat "$tmp/delivery-claim-a" "$tmp/delivery-claim-b")" == "$new_event" ]]
[[ "$(psql -Atc "SELECT attempts FROM notify.outbox WHERE event_id='$new_event'")" == 1 ]]
echo 'PASS locked consent skipped without attempts; concurrent eligible claims produce one lease'
# Force a short remaining lease in disposable data, then let it expire during a consent lock.
owner_role=$(psql -Atc "SELECT lease_actor_name FROM notify.outbox WHERE event_id='$new_event'")
[[ "$owner_role" == fixture_worker_a || "$owner_role" == fixture_worker_b ]]
psql -Atc "BEGIN; SELECT 1 FROM notify_access.delivery_consent WHERE tenant='$dt' FOR UPDATE; SELECT pg_sleep(4); COMMIT;" > "$tmp/expiry-lock" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='PgSleep' AND query LIKE '%delivery_consent WHERE tenant=%FOR UPDATE%'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
psql -c "UPDATE notify.outbox SET lease_until=clock_timestamp()+interval '2 seconds' WHERE event_id='$new_event'" >/dev/null
as_role "$owner_role" "SELECT payload FROM notify_access.prepare_delivery('$dt','$dr','$new_event',1)" > "$tmp/expiry-denied" & b=$!
blocked=0
for i in {1..15}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE usename='$owner_role' AND cardinality(pg_blocking_pids(pid))>0")" == 1 ]]; then blocked=1;break;fi
 sleep .05
done
[[ "$blocked" == 1 ]]
wait "$a";wait "$b"
[[ ! -s "$tmp/expiry-denied" ]]
echo 'PASS lease expired while waiting on consent; no payload released'
echo 'DELIVERY_CONSENT_FIXTURE_PASSED'
