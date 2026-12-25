#!/usr/bin/env bash
# Isolated test: network access only for locked NuGet restore. No production endpoint.
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=mcr.microsoft.com/dotnet/sdk@sha256:aff8e56307cc2389d1b07d60a2d9512402361d445be6e24630e1edf89ae50bcd
postgres=postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d
sdk_args=(--rm --cap-drop ALL --security-opt no-new-privileges --pids-limit 256 --memory 2g --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -e DOTNET_CLI_TELEMETRY_OPTOUT=1 -v "$PWD:/src:rw" -w /src)
docker run "${sdk_args[@]}" "$sdk" sh -ec 'dotnet restore tests/Notify.Postgres.Tests --locked-mode --configfile tests/Notify.Postgres.Tests/NuGet.Config --packages /src/.adapter-packages; dotnet list tests/Notify.Postgres.Tests package --include-transitive --vulnerable --no-restore --config tests/Notify.Postgres.Tests/NuGet.Config --format json > /src/.adapter-packages/advisories.json; dotnet nuget verify --all .adapter-packages/npgsql/10.0.4/npgsql.10.0.4.nupkg .adapter-packages/microsoft.extensions.logging.abstractions/10.0.0/microsoft.extensions.logging.abstractions.10.0.0.nupkg .adapter-packages/microsoft.extensions.dependencyinjection.abstractions/10.0.0/microsoft.extensions.dependencyinjection.abstractions.10.0.0.nupkg .adapter-packages/microsoft.identitymodel.jsonwebtokens/8.25.0/microsoft.identitymodel.jsonwebtokens.8.25.0.nupkg .adapter-packages/microsoft.identitymodel.tokens/8.25.0/microsoft.identitymodel.tokens.8.25.0.nupkg .adapter-packages/microsoft.identitymodel.logging/8.25.0/microsoft.identitymodel.logging.8.25.0.nupkg .adapter-packages/microsoft.identitymodel.abstractions/8.25.0/microsoft.identitymodel.abstractions.8.25.0.nupkg .adapter-packages/microsoft.bcl.cryptography/10.0.16/microsoft.bcl.cryptography.10.0.16.nupkg --verbosity quiet'
python3 - <<'AUDIT'
import json
from pathlib import Path
report=json.loads(Path('.adapter-packages/advisories.json').read_text())
assert report['version']==1 and report['sources']==['https://api.nuget.org/v3/index.json']
assert len(report['projects'])==1 and not report.get('problems')
project=report['projects'][0]
assert not project.get('problems') and len(project['frameworks'])==1
framework=project['frameworks'][0]
assert framework['framework']=='net10.0' and not framework.get('topLevelPackages') and not framework.get('transitivePackages'), 'Vulnerable packages reported'
print('PASS locked package audit and signature verification')
AUDIT
docker run "${sdk_args[@]}" --network none "$sdk" dotnet build tests/Notify.Postgres.Tests -c Release --no-restore
docker run --rm --network none --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --identity
cid=''
cleanup() { if [[ -n "$cid" ]]; then docker rm -fv "$cid" >/dev/null; fi; }
trap cleanup EXIT
# Network namespace has no external interface or published port; test-only trust.
cid=$(docker run -d --network none --pids-limit 128 --memory 512m --cpus 2 --security-opt no-new-privileges --mount type=volume,destination=/var/lib/postgresql/data --tmpfs /var/run/postgresql:rw,size=8m -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=notify_fixture "$postgres" -c listen_addresses=127.0.0.1 -c log_statement=none)
ready=0
for i in {1..60}; do
 if docker exec "$cid" sh -c 'test "$(cat /proc/1/comm)" = postgres' && docker exec "$cid" pg_isready -q -h 127.0.0.1 -d notify_fixture -U postgres; then ready=1;break;fi
 sleep 1
done
[[ "$ready" == 1 ]]
psql() { docker exec -i "$cid" psql -X -v ON_ERROR_STOP=1 -U postgres -d notify_fixture "$@"; }
psql < storage/postgres/001-foundation.sql
psql < storage/postgres/002-access.sql
psql < storage/postgres/003-invariants.sql
psql < storage/postgres/004-delivery-consent.sql
psql < storage/postgres/005-retire-legacy-claim.sql
psql < storage/postgres/006-recipient-consent.sql
psql < storage/postgres/007-connected-delivery.sql
psql < storage/postgres/008-held-expiry.sql
psql < storage/postgres/009-recipient-deletion.sql
psql < storage/postgres/010-devices.sql
psql < storage/postgres/011-retention-cleanup.sql
psql < storage/postgres/012-quiet-hours.sql
psql < storage/postgres/013-test-alert.sql
psql < tests/postgres/access-setup.sql
psql < tests/postgres/delivery-setup.sql
docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll

. tests/postgres/secure-connection.sh
