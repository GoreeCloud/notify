#!/usr/bin/env bash
# Runs a disposable Notify server for client tests on 127.0.0.1:PORT, then runs the given
# command with NOTIFY_PORT and NOTIFY_TOKENS set. Everything is removed afterwards.
# Usage: bash tests/android/serve.sh PORT COMMAND...
set -euo pipefail
port=$1; shift
[[ "$port" =~ ^[0-9]{4,5}$ ]]
cd "$(dirname "$0")/../.."
sdk=mcr.microsoft.com/dotnet/sdk@sha256:aff8e56307cc2389d1b07d60a2d9512402361d445be6e24630e1edf89ae50bcd
postgres=postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d
sdk_args=(--rm --cap-drop ALL --security-opt no-new-privileges --pids-limit 256 --memory 2g --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -e DOTNET_CLI_TELEMETRY_OPTOUT=1)
docker run "${sdk_args[@]}" -v "$PWD:/src:rw" -w /src "$sdk" sh -ec 'dotnet restore tests/Notify.Postgres.Tests --locked-mode --configfile tests/Notify.Postgres.Tests/NuGet.Config --packages /src/.adapter-packages && dotnet build tests/Notify.Postgres.Tests -c Release --no-restore'
cid=''; server=''
cleanup() {
 if [[ -n "$server" ]]; then docker rm -f "$server" >/dev/null 2>&1 || true; fi
 if [[ -n "$cid" ]]; then docker rm -fv "$cid" >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT
# Created first, so that cleanup also covers a port that is already taken.
# PostgreSQL listens inside the container only. The published port is the API's.
cid=$(docker create -p "127.0.0.1:$port:8080" --pids-limit 128 --memory 512m --cpus 2 --security-opt no-new-privileges --mount type=volume,destination=/var/lib/postgresql/data --tmpfs /var/run/postgresql:rw,size=8m -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=notify_fixture "$postgres" -c listen_addresses=127.0.0.1 -c log_statement=none)
docker start "$cid" >/dev/null
ready=0
for i in {1..60}; do
 if docker exec "$cid" sh -c 'test "$(cat /proc/1/comm)" = postgres' && docker exec "$cid" pg_isready -q -h 127.0.0.1 -d notify_fixture -U postgres; then ready=1;break;fi
 sleep 1
done
[[ "$ready" == 1 ]]
psql() { docker exec -i "$cid" psql -X -q -v ON_ERROR_STOP=1 -U postgres -d notify_fixture "$@"; }
for file in storage/postgres/[0-9]*.sql; do psql < "$file" >/dev/null; done
. tests/postgres/secure-setup.sh
mkdir -m 700 "$tls/out"
server=$(docker run -d "${sdk_args[@]}" --network "container:$cid" -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -v "$tls/out:/out:rw" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --serve /out/tokens.json)
for i in {1..60}; do
 if docker logs "$server" 2>/dev/null | grep -qx SERVING; then break; fi
 if ! docker inspect "$server" >/dev/null 2>&1; then echo 'Server stopped'; exit 1; fi
 sleep 1
done
docker logs "$server" 2>/dev/null | grep -qx SERVING
export NOTIFY_PORT=$port NOTIFY_TOKENS="$tls/out/tokens.json"
"$@"
