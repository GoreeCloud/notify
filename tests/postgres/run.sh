#!/usr/bin/env bash
# Disposable PostgreSQL qualification; no host port, private data or production credentials.
set -euo pipefail
cd "$(dirname "$0")/../.."
image=postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d
cid=''
cleanup() { if [[ -n "$cid" ]]; then docker rm -fv "$cid" >/dev/null; fi; }
trap cleanup EXIT
cid=$(docker run -d --network none --pids-limit 128 --memory 512m --cpus 2 --security-opt no-new-privileges --mount type=volume,destination=/var/lib/postgresql/data --tmpfs /var/run/postgresql:rw,size=8m -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=notify_fixture "$image" -c listen_addresses='' -c log_statement=none)
ready=0
for i in {1..60}; do
 if docker exec "$cid" pg_isready -q -d notify_fixture -U postgres && docker exec "$cid" psql -XAt -U postgres -d notify_fixture -c 'SELECT 1' 2>/dev/null | grep -qx 1; then ready=1;break;fi
 sleep 1
done
[[ "$ready" == 1 ]]
# Wait for the image entrypoint to finish its temporary startup phase.
for i in {1..30}; do
 if docker exec "$cid" sh -c 'test "$(cat /proc/1/comm)" = postgres' && docker exec "$cid" pg_isready -q -d notify_fixture -U postgres; then break; fi
 sleep 1
done
psql() { docker exec -i "$cid" psql -X -v ON_ERROR_STOP=1 -U postgres -d notify_fixture "$@"; }
psql -c 'SHOW server_version'
psql < storage/postgres/001-foundation.sql
psql < tests/postgres/fixture.sql
# Two actual sessions race on same idempotency key; both get identical event IDs.
t=00000000-0000-0000-0000-000000000020
r=00000000-0000-0000-0000-000000000021
p=00000000-0000-0000-0000-000000000022
tmp=$(mktemp -d)
trap 'rm -rf "$tmp";cleanup' EXIT
sql="SELECT event_id FROM notify.publish('$t','$r','$p','concurrent','race','{}');"
psql -Atc "$sql" > "$tmp/a" & a=$!
psql -Atc "$sql" > "$tmp/b" & b=$!
wait "$a"; wait "$b"; cmp "$tmp/a" "$tmp/b"
[[ "$(psql -Atc "SELECT count(*) FROM notify.outbox WHERE tenant='$t'")" == 1 ]]
# Claim racing workers may produce one result only.
sql="SELECT event_id FROM notify.claim('$t',30);"
psql -Atc "$sql" > "$tmp/a" & a=$!
psql -Atc "$sql" > "$tmp/b" & b=$!
wait "$a"; wait "$b"
[[ "$(cat "$tmp/a" "$tmp/b" | grep -c .)" == 1 ]]
echo 'PASS concurrent duplicate publication and competing workers'
# Commit-order replay: hold first transaction open, ensure second waits for stream.
t=00000000-0000-0000-0000-000000000030
psql -Atc "BEGIN; SELECT seq FROM notify.publish('$t','$r','$p','one','race','{}'); SELECT pg_sleep(3); COMMIT;" > "$tmp/first" & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='PgSleep' AND query LIKE '%000000000030%'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
psql -Atc "SELECT seq FROM notify.publish('$t','$r','$p','two','race','{}');" > "$tmp/second" & b=$!
blocked=0
for i in {1..20}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND cardinality(pg_blocking_pids(pid))>0 AND query LIKE '%000000000030%'")" == 1 ]]; then blocked=1;break;fi
 sleep .1
done
[[ "$blocked" == 1 ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.replay('$t','$r',0,100)")" == 0 ]]
wait "$a";wait "$b"
[[ "$(cat "$tmp/second")" == 2 ]]
[[ "$(psql -Atc "SELECT string_agg(seq::text,',' ORDER BY seq) FROM notify.replay('$t','$r',0,100)")" == 1,2 ]]
echo 'PASS commit-order serialization and replay'
# Test crash recovery of committed data and rollback of an in-flight transaction.
psql -Atc "BEGIN; SELECT seq FROM notify.publish('$t','$r','$p','crash-uncommitted','race','{}'); SELECT pg_sleep(30); COMMIT;" > "$tmp/crash" 2>&1 & a=$!
observed=0
for i in {1..30}; do
 if [[ "$(psql -Atc "SELECT count(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND wait_event='PgSleep' AND query LIKE '%crash-uncommitted%'")" == 1 ]]; then observed=1;break;fi
 sleep .1
done
[[ "$observed" == 1 ]]
docker kill --signal KILL "$cid" >/dev/null
if wait "$a"; then echo 'Unexpected successful crash transaction'; exit 1; fi
docker start "$cid" >/dev/null
ready=0
for i in {1..60}; do
 if docker exec "$cid" pg_isready -q -d notify_fixture -U postgres && docker exec "$cid" psql -XAt -U postgres -d notify_fixture -c 'SELECT 1' 2>/dev/null | grep -qx 1; then ready=1;break;fi
 sleep 1
done
[[ "$ready" == 1 ]]
[[ "$(psql -Atc "SELECT string_agg(seq::text,',' ORDER BY seq) FROM notify.replay('$t','$r',0,100)")" == 1,2 ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.outbox WHERE tenant='$t'")" == 2 ]]
[[ "$(psql -Atc "SELECT seq FROM notify.publish('$t','$r','$p','after-crash','race','{}')")" == 3 ]]
echo 'PASS abrupt process termination, committed outbox recovery and uncommitted rollback'
. tests/postgres/access.sh
echo 'POSTGRES_FIXTURE_PASSED'
