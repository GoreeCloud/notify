# Disposable fixture only. Sourced after recipient-consent.sh; applies migration 008.
ht=00000000-0000-0000-0000-000000000870
hr=00000000-0000-0000-0000-000000000871
hp=00000000-0000-0000-0000-000000000872
before=$(snapshot)
psql < storage/postgres/008-held-expiry.sql
[[ "$(snapshot)" == "$before" ]]
echo 'PASS migration 008 changes no consent, event or outbox row'
psql >/dev/null <<SQL
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$ht',true FROM pg_roles WHERE rolname IN ('fixture_worker_a','fixture_worker_b');
INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) VALUES
 ('$ht','$hr','$hp','alerts/yes',true,clock_timestamp()-interval '30 days'),('$ht','$hr','$hp','alerts/later',true,clock_timestamp());
SQL
# hpub KEY TOPIC AGE: publish, then backdate the synthetic event and its due time.
hpub() { psql -Atq -c "CREATE TEMP TABLE x AS SELECT event_id FROM notify.publish('$ht','$hr','$hp','$1','$2','{}'); UPDATE notify.event SET created_at=clock_timestamp()-interval '$3' WHERE event_id=(SELECT event_id FROM x); UPDATE notify.outbox SET due_at=clock_timestamp()-interval '$3' WHERE event_id=(SELECT event_id FROM x); SELECT event_id FROM x"; }
expire() { as_role "${2:-fixture_worker_a}" "SELECT notify_access.expire_held('$ht',86400,$1)"; }
for role in fixture_nogrant fixture_publisher fixture_reader; do deny "$role" "PERFORM notify_access.expire_held('$ht',86400,10)"; done
deny fixture_worker_a "PERFORM notify_access.expire_held('$cx',86400,10)"
for args in "3599,10" "31536001,10" "86400,0" "86400,1001" "NULL,10" "86400,NULL"; do
 if as_role fixture_worker_a "SELECT notify_access.expire_held('$ht',$args)" > "$tmp/h-invalid" 2>&1; then echo "FAILED bounds $args"; exit 1; fi
 grep -q 'invalid expiry request' "$tmp/h-invalid"
done
echo 'PASS only an active worker for the tenant can expire, within fixed bounds'
none=$(hpub none alerts/none '2 days'); recent=$(hpub recent alerts/none '2 hours')
covered=$(hpub covered alerts/yes '20 days'); toolate=$(hpub toolate alerts/later '3 days')
[[ "$(expire 100)" == 2 ]]
[[ "$(state "$none") $(state "$toolate") $(state "$recent") $(state "$covered")" == 'expired:0 expired:0 pending:0 pending:0' ]]
[[ "$(expire 100)" == 0 ]]
echo 'PASS expires old events without covering consent; keeps recent events and any consented event however old'
[[ "$(as_role fixture_worker_a "SELECT event_id FROM notify_access.claim_delivery('$ht',30)")" == "$covered" ]]
[[ "$(as_role fixture_worker_a "SELECT notify_access.finish('$ht','$hr','$covered',1,true,0)")" == t ]]
live=$(hpub live alerts/yes '4 days'); gone=$(hpub gone alerts/yes '5 days'); spent=$(hpub spent alerts/yes '6 days')
for i in 1 2 3; do as_role fixture_worker_a "SELECT * FROM notify_access.claim_delivery('$ht',300)" >/dev/null; done
psql >/dev/null <<SQL
UPDATE notify_access.delivery_consent SET enabled=false WHERE tenant='$ht' AND topic='alerts/yes';
UPDATE notify.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE event_id IN ('$gone','$spent');
UPDATE notify.outbox SET attempts=5 WHERE event_id='$spent';
SQL
[[ "$(expire 100)" == 1 ]]
[[ "$(state "$gone") $(state "$live") $(state "$spent") $(state "$covered")" == 'expired:1 leased:1 leased:5 dispatched:1' ]]
[[ "$(psql -Atc "SELECT lease_until IS NULL AND lease_actor IS NULL AND lease_actor_name IS NULL FROM notify.outbox WHERE event_id='$gone'")" == t ]]
[[ "$(as_role fixture_worker_a "SELECT notify_access.reap('$ht',10)")" == 1 ]]
echo 'PASS abandoned lease after revocation is expired; live, exhausted and finished work is left alone'
psql -c "UPDATE notify_access.delivery_consent SET enabled=true,allow_since=clock_timestamp()-interval '30 days' WHERE tenant='$ht'; INSERT INTO notify_access.delivery_consent VALUES('$ht','$hr','$hp','alerts/none',true,clock_timestamp()-interval '30 days')" >/dev/null
[[ "$(as_role fixture_worker_b "SELECT event_id FROM notify_access.claim_delivery('$ht',30)")" == "$recent" ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM notify_access.claim_delivery('$ht',30)")" ]]
[[ -z "$(as_role fixture_worker_a "SELECT * FROM notify_access.prepare_delivery('$ht','$hr','$gone',1)")" ]]
[[ "$(as_role fixture_worker_a "SELECT notify_access.finish('$ht','$hr','$gone',1,true,0)")" == f ]]
psql -c "INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active) SELECT oid,rolname,'$ht','$hr',true FROM pg_roles WHERE rolname='fixture_viewer'" >/dev/null
[[ "$(as_role fixture_viewer "SELECT count(*) FROM notify_access.replay('$ht','$hr',0,100) WHERE event_id IN ('$none','$toolate','$gone')")" == 3 ]]
echo 'PASS expiry is final for delivery, even with later backdated consent, and the inbox keeps every event'
psql -c "DELETE FROM notify_access.delivery_consent WHERE tenant='$ht'" >/dev/null
for i in 1 2 3 4 5 6 7; do hpub "batch$i" alerts/none "$((i+2)) days" > "$tmp/h$i"; done
[[ "$(expire 2)" == 2 ]]
[[ "$(state "$(cat "$tmp/h7")") $(state "$(cat "$tmp/h6")") $(state "$(cat "$tmp/h5")")" == 'expired:0 expired:0 pending:0' ]]
as_role fixture_worker_a "BEGIN; SELECT notify_access.expire_held('$ht',86400,2); SELECT pg_sleep(2); COMMIT;" > "$tmp/h-first" & a=$!
waitfor "$(sleeping fixture_worker_a)"
[[ "$(expire 100 fixture_worker_b)" == 3 ]]
wait "$a"; grep -qx 2 "$tmp/h-first"
[[ "$(expire 100)" == 0 ]]
echo 'PASS batches take the oldest first; concurrent workers split the backlog without waiting'
echo 'HELD_EXPIRY_FIXTURE_PASSED'
