# Sourced only by the disposable owner fixture after migration 002.
# Invalid legacy data must block 003 atomically, not be silently changed.
psql <<'SQL'
SELECT * FROM notify.publish('00000000-0000-0000-0000-000000000888','00000000-0000-0000-0000-000000000889','00000000-0000-0000-0000-000000000890','legacy-deep','alerts/security',('{"value":'||repeat('[',32)||'0'||repeat(']',32)||'}')::jsonb);
SQL
if psql < storage/postgres/003-invariants.sql > "$tmp/migration-rejected" 2>&1; then
 echo 'FAIL incompatible legacy payload migration'; exit 1
fi
grep -q 'payload_depth_bound' "$tmp/migration-rejected"
[[ "$(psql -Atc "SELECT to_regprocedure('notify.payload_depth_valid(jsonb)') IS NULL")" == t ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='00000000-0000-0000-0000-000000000888' AND idempotency_key='legacy-deep'")" == 1 ]]
echo 'PASS incompatible legacy data blocks migration; transaction rolled back, original retained'
# Remove ONLY this intentionally incompatible synthetic fixture row, not live data.
psql <<'SQL'
BEGIN;
DELETE FROM notify.outbox WHERE tenant='00000000-0000-0000-0000-000000000888' AND recipient='00000000-0000-0000-0000-000000000889';
DELETE FROM notify.event WHERE tenant='00000000-0000-0000-0000-000000000888' AND recipient='00000000-0000-0000-0000-000000000889' AND idempotency_key='legacy-deep';
DELETE FROM notify.stream WHERE tenant='00000000-0000-0000-0000-000000000888' AND recipient='00000000-0000-0000-0000-000000000889';
SELECT * FROM notify.publish('00000000-0000-0000-0000-000000000888','00000000-0000-0000-0000-000000000889','00000000-0000-0000-0000-000000000890','legacy-stale','alerts/security','{}');
UPDATE notify.outbox SET state='dead',attempts=5,generation=5,lease_actor=(SELECT oid FROM pg_roles WHERE rolname=session_user),lease_actor_name=session_user WHERE tenant='00000000-0000-0000-0000-000000000888';
COMMIT;
SQL
psql < storage/postgres/003-invariants.sql
[[ "$(psql -Atc "SELECT count(*) FROM notify.outbox WHERE tenant='00000000-0000-0000-0000-000000000888' AND state='dead' AND attempts=5 AND generation=5 AND lease_actor IS NULL AND lease_actor_name IS NULL")" == 1 ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.event WHERE tenant='00000000-0000-0000-0000-000000000888' AND idempotency_key='legacy-stale'")" == 1 ]]
echo 'PASS upgrade clears legacy stale ownership and preserves event/outbox records'
