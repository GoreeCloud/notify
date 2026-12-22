# Disposable fixture only. Registered devices: scope, limit, removal and grant withdrawal.
vt=00000000-0000-0000-0000-000000000950
va=00000000-0000-0000-0000-000000000951
vb=00000000-0000-0000-0000-000000000952
state() { psql -Atc "SELECT md5(coalesce((SELECT string_agg(o::text,'|' ORDER BY o.tenant,o.recipient,o.event_id) FROM notify.outbox o),'')||coalesce((SELECT string_agg((g.role_name,g.tenant,g.recipient,g.active,g.manage_consent)::text,'|' ORDER BY g.role_name,g.tenant,g.recipient) FROM notify_access.read_grant g),''))"; }
before=$(state)
psql < storage/postgres/010-devices.sql
[[ "$(state)" == "$before" ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.read_grant WHERE use_devices")" == 0 ]]
[[ "$(psql -Atc "SELECT bool_and(has_function_privilege('notify_recipient',f,'EXECUTE') AND NOT has_function_privilege('notify_worker',f,'EXECUTE') AND NOT has_function_privilege('notify_publisher',f,'EXECUTE')) FROM unnest(ARRAY['notify_access.register_device(uuid,uuid,uuid,text)','notify_access.list_devices(uuid,uuid)','notify_access.revoke_device(uuid,uuid,uuid)','notify_access.device_seen(uuid,uuid,uuid)']) f")" == t ]]
[[ "$(psql -Atc "SELECT has_function_privilege('notify_worker','notify_access.prepare_delivery(uuid,uuid,uuid,bigint)','EXECUTE') AND NOT has_function_privilege('notify_recipient','notify_access.prepare_delivery(uuid,uuid,uuid,bigint)','EXECUTE') AND NOT has_function_privilege('notify_recipient','notify_access.require_device_grant(uuid,uuid,boolean)','EXECUTE') AND NOT has_table_privilege('notify_recipient','notify_access.device','SELECT')")" == t ]]
echo 'PASS migration 010 changes no queued row or existing grant and nobody gains device use'
psql -c "CREATE ROLE fixture_phone_a LOGIN IN ROLE notify_recipient; CREATE ROLE fixture_phone_b LOGIN IN ROLE notify_recipient; INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active) SELECT p.oid,p.rolname,'$vt',v.r::uuid,true FROM pg_roles p JOIN (VALUES ('fixture_phone_a','$va'),('fixture_phone_b','$vb')) v(n,r) ON v.n=p.rolname" >/dev/null
dev() { printf '00000000-0000-4000-8000-%012d' "$1"; }
reg() { echo "notify_access.register_device('$vt','$2','$(dev "$3")','$4')" | { read -r q; as_role "$1" "SELECT created FROM $q"; }; }
denyall() { deny "$1" "PERFORM * FROM notify_access.register_device('$vt','$2','$(dev 1)','Phone')"; deny "$1" "PERFORM * FROM notify_access.list_devices('$vt','$2')"; deny "$1" "PERFORM notify_access.revoke_device('$vt','$2','$(dev 1)')"; deny "$1" "PERFORM notify_access.device_seen('$vt','$2','$(dev 1)')"; }
denyall fixture_phone_a "$va"
psql -c "UPDATE notify_access.read_grant SET use_devices=true WHERE tenant='$vt'" >/dev/null
denyall fixture_phone_a "$vb"; denyall fixture_publisher "$va"; denyall fixture_worker_b "$va"
echo 'PASS inbox access alone gives no device use, and a recipient cannot reach another one'
[[ "$(reg fixture_phone_a "$va" 1 'Kitchen phone')" == t ]]
[[ "$(reg fixture_phone_a "$va" 1 'Hall phone')" == f ]]
[[ "$(reg fixture_phone_b "$vb" 1 'Other phone')" == t ]]
[[ "$(as_role fixture_phone_a "SELECT display_name||':'||(last_seen_at IS NULL) FROM notify_access.list_devices('$vt','$va')")" == 'Hall phone:true' ]]
[[ "$(as_role fixture_phone_a "SELECT notify_access.device_seen('$vt','$va','$(dev 1)')||':'||notify_access.device_seen('$vt','$va','$(dev 2)')")" == true:false ]]
[[ "$(as_role fixture_phone_a "SELECT last_seen_at IS NOT NULL FROM notify_access.list_devices('$vt','$va')")" == t ]]
fails() { local got; got=$(as_role "$1" "DO \$x\$ BEGIN PERFORM * FROM notify_access.register_device('$vt','$va',$2,$3); RAISE EXCEPTION 'accepted'; EXCEPTION WHEN $4 THEN NULL; END \$x\$; SELECT 'refused'" | tail -1); [[ "$got" == refused ]]; }
for bad in "''" "' x'" "'x '" "repeat('x',61)" "E'a\\nb'" "U&'a\\202Eb'" "U&'a\\200Bb'" "U&'e\\0301'"; do fails fixture_phone_a "'$(dev 3)'" "$bad" check_violation; done
fails fixture_phone_a NULL "'x'" invalid_parameter_value
fails fixture_phone_a "'00000000-0000-0000-0000-000000000000'" "'x'" invalid_parameter_value
echo 'PASS registration repeats safely, the same ID is separate per recipient, and misleading names are refused'
for i in 2 3 4 5 6 7; do reg fixture_phone_a "$va" "$i" "Device $i" >/dev/null; done
# One place left, two simultaneous registrations. The second one waits for the first.
as_role fixture_phone_a "BEGIN; SELECT created FROM notify_access.register_device('$vt','$va','$(dev 8)','Eighth'); SELECT pg_sleep(2); COMMIT;" > "$tmp/d-one" & a=$!
waitfor "$(sleeping fixture_phone_a)"
as_role fixture_phone_a "SELECT created FROM notify_access.register_device('$vt','$va','$(dev 9)','Ninth')" > "$tmp/d-two" 2>/dev/null & b=$!
waitfor "$(blockedq fixture_phone_a)"; wait "$a"; if wait "$b"; then echo 'FAILED device limit'; exit 1; fi
grep -qx t "$tmp/d-one"
fails fixture_phone_a "'$(dev 9)'" "'Ninth'" unique_violation
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.device WHERE recipient='$va'")" == 8 ]]
echo 'PASS eight devices at most, also under simultaneous registration'
[[ "$(as_role fixture_phone_a "SELECT notify_access.revoke_device('$vt','$va','$(dev 1)')||':'||notify_access.revoke_device('$vt','$va','$(dev 1)')")" == true:false ]]
fails fixture_phone_a "'$(dev 1)'" "'Back again'" no_data_found
[[ "$(as_role fixture_phone_a "SELECT notify_access.device_seen('$vt','$va','$(dev 1)')")" == f ]]
[[ "$(as_role fixture_phone_b "SELECT notify_access.device_seen('$vt','$vb','$(dev 1)')")" == t ]]
[[ "$(reg fixture_phone_a "$va" 9 'Ninth')" == t ]]
psql -c "INSERT INTO notify_access.device(tenant,recipient,device,display_name,revoked_at) SELECT '$vt','$va',gen_random_uuid(),'Old',clock_timestamp()-interval '1 day' FROM generate_series(1,150)" >/dev/null
[[ "$(as_role fixture_phone_a "SELECT notify_access.revoke_device('$vt','$va','$(dev 9)')")" == t ]]
[[ "$(psql -Atc "SELECT count(*) FILTER (WHERE revoked_at IS NOT NULL)||':'||count(*) FILTER (WHERE revoked_at IS NULL)||':'||bool_or(device='$(dev 1)') FROM notify_access.device WHERE recipient='$va'")" == 100:7:true ]]
echo 'PASS a removed device stays out, frees its place, and old removals are trimmed'
psql -c "UPDATE notify_access.read_grant SET use_devices=false WHERE role_name='fixture_phone_a'; UPDATE notify_access.read_grant SET active=false WHERE role_name='fixture_phone_b'" >/dev/null
denyall fixture_phone_a "$va"; denyall fixture_phone_b "$vb"
echo 'PASS withdrawing the grant ends device use'
echo 'DEVICES_FIXTURE_PASSED'
