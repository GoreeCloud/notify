# Sourced only in run-adapter.sh, after the earlier disposable adapter test.
# Generate ephemeral CA, server cert, wrong CA and SCRAM secret in private local storage.
tls=$(mktemp -d)
chmod 700 "$tls"
trap 'rm -rf -- "$tls"; cleanup' EXIT
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=NotifyFixtureCA -keyout "$tls/ca.key" -out "$tls/ca.crt" >/dev/null 2>&1
openssl req -newkey rsa:2048 -nodes -subj /CN=localhost -keyout "$tls/server.key" -out "$tls/server.csr" >/dev/null 2>&1
printf '%s\n' 'subjectAltName=DNS:localhost' 'extendedKeyUsage=serverAuth' > "$tls/server.ext"
openssl x509 -req -in "$tls/server.csr" -CA "$tls/ca.crt" -CAkey "$tls/ca.key" -CAcreateserial -days 1 -extfile "$tls/server.ext" -out "$tls/server.crt" >/dev/null 2>&1
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=WrongFixtureCA -keyout "$tls/wrong.key" -out "$tls/wrong.crt" >/dev/null 2>&1
openssl rand -hex 32 | tr -d '\n' > "$tls/password"
chmod 600 "$tls/"*.key "$tls/password"
# Copy only server cert/key to the isolated PostgreSQL container; never copy CA private keys.
docker cp "$tls/server.crt" "$cid:/var/lib/postgresql/data/fixture-server.crt"
docker cp "$tls/server.key" "$cid:/var/lib/postgresql/data/fixture-server.key"
docker exec -u 0 "$cid" sh -ec 'chown postgres:postgres /var/lib/postgresql/data/fixture-server.crt /var/lib/postgresql/data/fixture-server.key; chmod 600 /var/lib/postgresql/data/fixture-server.key'
# Fixture roles and credentials only. No SQL or secrets echoed.
python3 - "$tls/password" <<'PY' | psql >/dev/null
import pathlib,sys
password=pathlib.Path(sys.argv[1]).read_text()
assert len(password)==64 and all(c in '0123456789abcdef' for c in password)
print("SET password_encryption='scram-sha-256';")
roles={'fixture_secure_publisher':'notify_publisher','fixture_secure_reader':'notify_recipient','fixture_secure_worker':'notify_worker','fixture_secure_mixed':'notify_publisher,notify_recipient','fixture_secure_elevated':'notify_publisher','fixture_secure_raw':'notify_publisher','fixture_secure_unmapped':'notify_publisher','fixture_secure_manager':'notify_recipient','fixture_secure_device':'notify_recipient','fixture_secure_guest':'notify_recipient','fixture_secure_inbox':'notify_recipient','fixture_secure_deleter':'notify_recipient'}
for role,groups in roles.items():
 print(f"CREATE ROLE {role} LOGIN PASSWORD '{password}' IN ROLE {groups}" + (' CREATEDB' if role=='fixture_secure_elevated' else '') + ';')
print("GRANT USAGE ON SCHEMA notify TO fixture_secure_raw;")
print("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000401','alerts/security','00000000-0000-0000-0000-000000000402',true,true FROM pg_roles WHERE rolname='fixture_secure_publisher';")
print("INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active) SELECT oid,rolname,'00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000401',true FROM pg_roles WHERE rolname='fixture_secure_reader';")
print("INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,manage_consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000401',true,true FROM pg_roles WHERE rolname='fixture_secure_manager';")
print("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000401','alerts/unnamed','00000000-0000-0000-0000-000000000403',true,true FROM pg_roles WHERE rolname='fixture_secure_unmapped';")
print("INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,delete_events) SELECT oid,rolname,'00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000401',true,true FROM pg_roles WHERE rolname='fixture_secure_deleter';")
print("INSERT INTO notify_access.publisher_profile VALUES('00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000402','Fixture Security');")
print("INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'00000000-0000-0000-0000-000000000400',true FROM pg_roles WHERE rolname='fixture_secure_worker';")
print("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000600','00000000-0000-0000-0000-000000000601',topic,'00000000-0000-0000-0000-000000000602',true,true FROM pg_roles CROSS JOIN (VALUES ('alerts/delivery'),('alerts/held')) v(topic) WHERE rolname='fixture_secure_publisher';")
print("INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'00000000-0000-0000-0000-000000000600',true FROM pg_roles WHERE rolname='fixture_secure_worker';")
print("INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) VALUES('00000000-0000-0000-0000-000000000400','00000000-0000-0000-0000-000000000401','00000000-0000-0000-0000-000000000402','alerts/security',true,clock_timestamp());")
print("INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) VALUES('00000000-0000-0000-0000-000000000600','00000000-0000-0000-0000-000000000601','00000000-0000-0000-0000-000000000602','alerts/delivery',true,clock_timestamp());")
print("INSERT INTO notify_access.publisher_profile VALUES('00000000-0000-0000-0000-000000000700','00000000-0000-0000-0000-000000000703','Connected Fixture');")
print("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000700',r::uuid,'alerts/device','00000000-0000-0000-0000-000000000703',true,true FROM pg_roles CROSS JOIN (VALUES ('00000000-0000-0000-0000-000000000701'),('00000000-0000-0000-0000-000000000702')) v(r) WHERE rolname='fixture_secure_publisher';")
print("INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,manage_consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000700',r::uuid,true,true FROM pg_roles CROSS JOIN (VALUES ('00000000-0000-0000-0000-000000000701'),('00000000-0000-0000-0000-000000000702')) v(r) WHERE rolname='fixture_secure_manager';")
print("INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'00000000-0000-0000-0000-000000000700',true FROM pg_roles WHERE rolname='fixture_secure_worker';")
print("INSERT INTO notify_access.publisher_profile VALUES('00000000-0000-0000-0000-000000000750','00000000-0000-0000-0000-000000000753','Stream Fixture');")
print("INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent) SELECT oid,rolname,'00000000-0000-0000-0000-000000000750','00000000-0000-0000-0000-000000000751','alerts/device','00000000-0000-0000-0000-000000000753',true,true FROM pg_roles WHERE rolname='fixture_secure_publisher';")
print("INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,use_devices) SELECT p.oid,p.rolname,'00000000-0000-0000-0000-000000000750',v.r::uuid,true,v.u FROM pg_roles p JOIN (VALUES ('fixture_secure_device','00000000-0000-0000-0000-000000000751',true),('fixture_secure_guest','00000000-0000-0000-0000-000000000752',true),('fixture_secure_inbox','00000000-0000-0000-0000-000000000751',false)) v(n,r,u) ON v.n=p.rolname;")
print("INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'00000000-0000-0000-0000-000000000750',true FROM pg_roles WHERE rolname='fixture_secure_worker';")
print("INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) VALUES('00000000-0000-0000-0000-000000000750','00000000-0000-0000-0000-000000000751','00000000-0000-0000-0000-000000000753','alerts/device',true,clock_timestamp());")
PY
# Replace HBA only in disposable fixture. Local owner remains available via Unix socket.
docker exec -u postgres -i "$cid" sh -ec 'cat > /var/lib/postgresql/data/pg_hba.conf' <<'HBA'
local all postgres trust
hostssl notify_fixture all 127.0.0.1/32 scram-sha-256
hostnossl all all 127.0.0.1/32 reject
HBA
psql -c "ALTER SYSTEM SET ssl='on'" >/dev/null
psql -c "ALTER SYSTEM SET ssl_cert_file='fixture-server.crt'" >/dev/null
psql -c "ALTER SYSTEM SET ssl_key_file='fixture-server.key'" >/dev/null
psql -c "SELECT pg_reload_conf()" >/dev/null
ready=0
for i in {1..30}; do
 if [[ "$(psql -Atc 'SHOW ssl')" == on ]]; then ready=1;break;fi
 sleep 1
done
[[ "$ready" == 1 ]]
# Only mount CA public certificates and the ephemeral password into the SDK test container.
mkdir -m 700 "$tls/client"
cp "$tls/ca.crt" "$tls/wrong.crt" "$tls/password" "$tls/client/"
chmod 600 "$tls/client/password"
docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --secure-connection

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --http-api

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --delivery-consent

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --connected-delivery

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --device-http

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --identity-api

docker run --rm --network "container:$cid" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 512m --cpus 2 --user "$(id -u):$(id -g)" -e HOME=/tmp -e DOTNET_CLI_HOME=/tmp -v "$PWD:/src:ro" -v "$tls/client:/fixture-tls:ro" -w /src "$sdk" dotnet tests/Notify.Postgres.Tests/bin/Release/net10.0/Notify.Postgres.Tests.dll --operations
