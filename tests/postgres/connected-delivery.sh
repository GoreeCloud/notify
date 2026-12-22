# Disposable fixture only. A device that is offline must not cost its events any attempt.
et=00000000-0000-0000-0000-000000000900
on=00000000-0000-0000-0000-000000000901
off=00000000-0000-0000-0000-000000000902
ep=00000000-0000-0000-0000-000000000903
[[ "$(psql -Atc "SELECT to_regprocedure('notify_access.claim_delivery(uuid,integer,uuid[])') IS NULL")" == t ]]
rows() { psql -Atc "SELECT md5(string_agg(o::text,'|' ORDER BY o.tenant,o.recipient,o.event_id)) FROM notify.outbox o"; }
before=$(rows)
psql < storage/postgres/007-connected-delivery.sql
[[ "$(rows)" == "$before" ]]
[[ "$(psql -Atc "SELECT bool_and(has_function_privilege('notify_worker',f,'EXECUTE') AND NOT has_function_privilege('notify_publisher',f,'EXECUTE') AND NOT has_function_privilege('notify_recipient',f,'EXECUTE')) AND count(*)=3 FROM unnest(ARRAY['notify_access.claim_delivery(uuid,integer)','notify_access.claim_delivery(uuid,integer,uuid[])','notify_access.release_delivery(uuid,uuid,uuid,bigint)']) f")" == t ]]
echo 'PASS migration 007 changes no queued row and grants only workers'
psql -c "INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$et',true FROM pg_roles WHERE rolname IN ('fixture_worker_a','fixture_worker_b'); INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since) SELECT '$et',r,'$ep','alerts/security',true,clock_timestamp() FROM unnest(ARRAY['$on','$off']::uuid[]) r" >/dev/null
# The offline recipient's event is older, so an unscoped claim would take it first.
e_off=$(psql -Atc "SELECT event_id FROM notify.publish('$et','$off','$ep','one','alerts/security','{}')")
e_on=$(psql -Atc "SELECT event_id FROM notify.publish('$et','$on','$ep','one','alerts/security','{}')")
claimr() { as_role "$1" "SELECT event_id||':'||generation||':'||attempts FROM notify_access.claim_delivery('$et',30,ARRAY[$2]::uuid[])"; }
release() { as_role "$1" "SELECT notify_access.release_delivery('$et','$2','$3',$4)"; }
[[ "$(claimr fixture_worker_a "'$on'")" == "$e_on:1:1" ]]
[[ -z "$(claimr fixture_worker_b "'$on'")" ]]
[[ "$(psql -Atc "SELECT state||attempts||':'||generation FROM notify.outbox WHERE event_id='$e_off'")" == pending0:0 ]]
echo 'PASS only named recipients are claimed; the offline recipient keeps every attempt'
[[ "$(release fixture_worker_b "$on" "$e_on" 1)" == f ]]
[[ "$(release fixture_worker_a "$on" "$e_on" 2)" == f ]]
[[ "$(release fixture_worker_a "$off" "$e_on" 1)" == f ]]
[[ "$(release fixture_worker_a "$on" "$e_on" 1)" == t ]]
[[ "$(release fixture_worker_a "$on" "$e_on" 1)" == f ]]
[[ "$(as_role fixture_worker_a "SELECT notify_access.finish('$et','$on','$e_on',1,true,0)")" == f ]]
[[ -z "$(as_role fixture_worker_a "SELECT * FROM notify_access.prepare_delivery('$et','$on','$e_on',1)")" ]]
for i in 2 3 4 5 6 7; do [[ "$(claimr fixture_worker_b "'$off','$on'" | cut -d: -f3)" == 1 ]]
 psql -Atc "SELECT recipient||' '||event_id||' '||generation FROM notify.outbox WHERE tenant='$et' AND state='leased'" > "$tmp/leased"
 read -r lr le lg < "$tmp/leased"; [[ "$(release fixture_worker_b "$lr" "$le" "$lg")" == t ]]; done
[[ "$(psql -Atc "SELECT count(*)||':'||sum(attempts)||':'||bool_and(state='pending') FROM notify.outbox WHERE tenant='$et'")" == 2:0:true ]]
echo 'PASS release needs the exact live owned lease, retires its generation and gives the attempt back'
[[ "$(claimr fixture_worker_a "'$on'" | cut -d: -f1,3)" == "$e_on:1" ]]
g=$(psql -Atc "SELECT generation FROM notify.outbox WHERE event_id='$e_on'")
psql -c "UPDATE notify.outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE event_id='$e_on'" >/dev/null
[[ "$(release fixture_worker_a "$on" "$e_on" "$g")" == f ]]
[[ "$(claimr fixture_worker_b "'$on'")" == "$e_on:$((g+1)):2" ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$et','$on','$e_on',$((g+1)),true,0)")" == t ]]
[[ "$(release fixture_worker_b "$on" "$e_on" $((g+1)))" == f ]]
[[ "$(psql -Atc "SELECT state||attempts FROM notify.outbox WHERE event_id='$e_on'")" == dispatched2 ]]
echo 'PASS an expired or finished lease cannot be released and its attempt stays counted'
psql -c "UPDATE notify_access.delivery_consent SET enabled=false WHERE tenant='$et'" >/dev/null
[[ -z "$(claimr fixture_worker_a "'$off'")" ]]
psql -c "UPDATE notify_access.delivery_consent SET enabled=true WHERE tenant='$et'" >/dev/null
psql -c "UPDATE notify_access.worker_grant SET active=false WHERE role_name='fixture_worker_a' AND tenant='$et'" >/dev/null
for who in fixture_worker_a fixture_nogrant fixture_publisher fixture_reader; do
 deny "$who" "PERFORM * FROM notify_access.claim_delivery('$et',30,ARRAY['$off']::uuid[])"
 deny "$who" "PERFORM notify_access.release_delivery('$et','$off','$e_off',1)"
done
for bad in "NULL" "ARRAY[]::uuid[]" "ARRAY[NULL]::uuid[]" "ARRAY[ARRAY['$off']]::uuid[]" "array_fill('$off'::uuid,ARRAY[257])"; do
 code=$(as_role fixture_worker_b "DO \$x\$ BEGIN PERFORM * FROM notify_access.claim_delivery('$et',30,$bad); RAISE EXCEPTION 'accepted'; EXCEPTION WHEN invalid_parameter_value THEN NULL; END \$x\$; SELECT 'rejected'" | tail -1)
 [[ "$code" == rejected ]]
done
[[ "$(psql -Atc "SELECT state||attempts FROM notify.outbox WHERE event_id='$e_off'")" == pending0 ]]
echo 'PASS consent, revoked grants, other roles and malformed recipient lists are refused'
echo 'CONNECTED_DELIVERY_FIXTURE_PASSED'
