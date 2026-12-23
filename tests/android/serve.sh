#!/usr/bin/env bash
# Runs a disposable Notify server and Identity engine for client tests, then runs the given command.
# An emulator reaches them at https://10.0.2.2:PORT and https://10.0.2.2:IDENTITY_PORT, this computer
# at localhost. The command gets NOTIFY_PORT, IDENTITY_PORT, NOTIFY_CA and NOTIFY_CONFIG (addresses,
# test people and secrets). Everything is removed afterwards.
# Usage: bash tests/android/serve.sh PORT IDENTITY_PORT COMMAND...
set -euo pipefail
port=$1; identity_port=$2; shift 2
[[ "$port" =~ ^[0-9]{4,5}$ && "$identity_port" =~ ^[0-9]{4,5}$ ]]
cd "$(dirname "$0")/../.."
sdk=mcr.microsoft.com/dotnet/sdk@sha256:aff8e56307cc2389d1b07d60a2d9512402361d445be6e24630e1edf89ae50bcd
postgres=postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d
# Upstream 26.8.4, the version that GoreeCloud Identity's engine is built from.
keycloak=quay.io/keycloak/keycloak@sha256:2fb894a2f22d48cecaf538fa7c552e6cbd8958dbd4f39f5c2718fbdf37778b17
redirect=com.goreecloud.notify.dev:/signed-in
sdk_args=(--rm --cap-drop ALL --security-opt no-new-privileges --pids-limit 256 --memory 2g --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -e DOTNET_CLI_TELEMETRY_OPTOUT=1)
docker run "${sdk_args[@]}" -v "$PWD:/src:rw" -w /src "$sdk" sh -ec 'dotnet restore tests/Notify.Postgres.Tests --locked-mode --configfile tests/Notify.Postgres.Tests/NuGet.Config --packages /src/.adapter-packages && dotnet build tests/Notify.Postgres.Tests -c Release --no-restore'
cid=''; server=''; engine=''; network=''
cleanup() {
 local result=$?
 # Why Identity refused something. Made-up people only, and no secrets.
 if [[ "$result" != 0 && -n "$engine" ]]; then docker logs "$engine" 2>&1 | grep -o 'type="[A-Z_]*_ERROR".*' | grep -oE '(type|clientId|error|reason|grant_type|scope)="[^"]*"' | tail -40 || true; fi
 if [[ -n "$server" ]]; then docker rm -f "$server" >/dev/null 2>&1 || true; fi
 if [[ -n "$engine" ]]; then docker rm -fv "$engine" >/dev/null 2>&1 || true; fi
 if [[ -n "$cid" ]]; then docker rm -fv "$cid" >/dev/null 2>&1 || true; fi
 if [[ -n "$network" ]]; then docker network rm "$network" >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT
# Created first, so that cleanup also covers a port that is already taken.
# PostgreSQL listens inside the container only. The other two share its network, and the address
# 10.0.2.2 there makes the emulator's name for this computer work inside as well.
network=$(docker network create --subnet 10.0.2.0/24 "notify-client-test-$$")
cid=$(docker create --network "$network" --ip 10.0.2.2 -p "127.0.0.1:$port:$port" -p "127.0.0.1:$identity_port:$identity_port" --pids-limit 128 --memory 512m --cpus 2 --security-opt no-new-privileges --mount type=volume,destination=/var/lib/postgresql/data --tmpfs /var/run/postgresql:rw,size=8m -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=notify_fixture "$postgres" -c listen_addresses=127.0.0.1 -c log_statement=none)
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
# One certificate for both servers, valid under both names.
openssl req -newkey rsa:2048 -nodes -subj /CN=NotifyClientTest -keyout "$tls/client/phone.key" -out "$tls/phone.csr" >/dev/null 2>&1
printf '%s\n' 'subjectAltName=IP:10.0.2.2,DNS:localhost' 'extendedKeyUsage=serverAuth' > "$tls/phone.ext"
openssl x509 -req -in "$tls/phone.csr" -CA "$tls/ca.crt" -CAkey "$tls/ca.key" -CAcreateserial -days 1 -extfile "$tls/phone.ext" -out "$tls/client/phone.crt" >/dev/null 2>&1
admin=$(openssl rand -hex 24)
(umask 077; printf '%s\n' KC_BOOTSTRAP_ADMIN_USERNAME=admin "KC_BOOTSTRAP_ADMIN_PASSWORD=$admin" "KC_HOSTNAME=https://10.0.2.2:$identity_port" "KC_HTTPS_PORT=$identity_port" KC_HTTPS_CERTIFICATE_FILE=/tls/phone.crt KC_HTTPS_CERTIFICATE_KEY_FILE=/tls/phone.key KC_HTTP_PORT=18081 > "$tls/engine.env")
engine=$(docker run -d --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 512 --memory 1536m --cpus 2 --user "$(id -u):0" --env-file "$tls/engine.env" -v "$tls/client:/tls:ro" "$keycloak" start-dev)
for i in {1..90}; do
 if curl -fsS --cacert "$tls/ca.crt" -o /dev/null "https://localhost:$identity_port/realms/master/.well-known/openid-configuration" 2>/dev/null; then break; fi
 if [[ "$(docker inspect -f '{{.State.Running}}' "$engine")" != true ]]; then docker logs "$engine" | tail -20; echo 'Identity engine stopped'; exit 1; fi
 sleep 2
done
mkdir -m 700 "$tls/out"
python3 tests/android/identity.py "https://10.0.2.2:$identity_port" "$tls/ca.crt" "$tls/out/config.json" "$redirect" <<< "$admin"
python3 - "$tls/out/config.json" "https://10.0.2.2:$port" <<'PY'
import json,sys
path,resource=sys.argv[1:]
config=json.load(open(path)); config["resource"]=resource; json.dump(config,open(path,"w"))
PY
server=$(docker run -d "${sdk_args[@]}" --network "container:$cid" -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -v "$tls/out:/out:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --serve /out/config.json)
for i in {1..60}; do
 if docker logs "$server" 2>/dev/null | grep -x SERVING >/dev/null; then break; fi
 if ! docker inspect "$server" >/dev/null 2>&1; then echo 'Server stopped'; exit 1; fi
 sleep 1
done
docker logs "$server" 2>/dev/null | grep -x SERVING >/dev/null
export NOTIFY_PORT=$port IDENTITY_PORT=$identity_port NOTIFY_CA="$tls/ca.crt" NOTIFY_CONFIG="$tls/out/config.json"
"$@"
