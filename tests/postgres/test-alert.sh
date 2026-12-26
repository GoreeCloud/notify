# Disposable fixture only. Sourced after the earlier fixtures; applies migration 013.
xt=00000000-0000-0000-0000-0000000009c0
xa=00000000-0000-0000-0000-0000000009c1
xb=00000000-0000-0000-0000-0000000009c2
xn=00000000-0000-0000-0000-0000000009c8
xp=00000000-0000-0000-0000-0000000009c3
me=00000000-0000-4000-8000-000000000001
xrows() { psql -Atc "SELECT (SELECT md5(string_agg(o::text,'|' ORDER BY event_id)) FROM notify.outbox o)||(SELECT md5(string_agg(c::text,'|' ORDER BY tenant,recipient,publisher,topic)) FROM notify_access.delivery_consent c)||(SELECT md5(string_agg(h::text,'|' ORDER BY change_id)) FROM notify_access.delivery_consent_history h)||(SELECT md5(string_agg(g::text,'|' ORDER BY role_name,tenant,recipient,topic)) FROM notify_access.publish_grant g)||(SELECT count(*) FROM notify_access.publisher_profile)"; }
before=$(xrows)
psql < storage/postgres/013-test-alert.sql
[[ "$(xrows)" == "$before" ]]
[[ "$(psql -Atc "SELECT bool_and(has_function_privilege('notify_recipient',f,'EXECUTE') AND NOT has_function_privilege('notify_worker',f,'EXECUTE') AND NOT has_function_privilege('notify_publisher',f,'EXECUTE')) FROM unnest(ARRAY['notify_access.send_test_alert(uuid,uuid)','notify_access.list_delivery_consent(uuid,uuid,uuid,text,integer)']) f")" == t ]]
[[ "$(psql -Atc "SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='notify_access' AND (pg_get_userbyid(p.proowner)<>'notify_access_owner' OR has_function_privilege('public',p.oid,'EXECUTE'))")" == 0 ]]
[[ "$(psql -Atc "SELECT has_table_privilege('notify_recipient','notify_access.publisher_profile','INSERT') OR has_table_privilege('notify_recipient','notify_access.delivery_consent','INSERT')")" == f ]]
echo 'PASS migration 013 changes no event, consent, grant or name, and gives recipients one function and no table'
psql >/dev/null <<SQL
CREATE ROLE fixture_tester LOGIN IN ROLE notify_recipient;
CREATE ROLE fixture_tester_b LOGIN IN ROLE notify_recipient;
CREATE ROLE fixture_tester_sources LOGIN IN ROLE notify_recipient;
INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,manage_consent,use_devices)
 SELECT oid,rolname,'$xt',v.r::uuid,true,v.m,v.d FROM pg_roles JOIN (VALUES ('fixture_tester','$xa',false,true),('fixture_tester_b','$xb',false,true),('fixture_tester_sources','$xa',true,false)) v(n,r,m,d) ON v.n=rolname;
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$xt',true FROM pg_roles WHERE rolname='fixture_worker_b';
INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent)
 SELECT oid,rolname,'$xt','$xa','home/door','$xp',true,true FROM pg_roles WHERE rolname='fixture_publisher';
INSERT INTO notify_access.publisher_profile VALUES('$xt','$xp','Home');
SQL
xsend="notify_access.send_test_alert('$xt','$xa')"
xclaim() { as_role fixture_worker_b "SELECT event_id FROM notify_access.claim_delivery('$xt',30,ARRAY['$xa','$xb']::uuid[])"; }
# Quiet hours around this moment, so the test alert has to come through them.
psql -c "INSERT INTO notify_access.quiet_hours SELECT '$xt','$xa',(m+1380)%1440,(m+60)%1440,'UTC' FROM (SELECT (extract(hour FROM t)*60+extract(minute FROM t))::int FROM (SELECT clock_timestamp() AT TIME ZONE 'UTC') v(t)) w(m)" >/dev/null
IFS='|' read -r one seq created < <(as_role fixture_tester "SELECT event_id,seq,created FROM $xsend")
[[ "$seq:$created" == 1:t && "$(as_role fixture_tester "SELECT event_id||':'||seq||':'||created FROM $xsend")" == "$one:1:false" ]]
[[ "$(xclaim)" == "$one" && -z "$(xclaim)" ]]
[[ "$(as_role fixture_worker_b "SELECT topic||'|'||(payload->>'title')||'|'||publisher_name||'|'||publisher||'|'||(SELECT string_agg(k,',' ORDER BY k) FROM jsonb_object_keys(payload) k) FROM notify_access.prepare_delivery('$xt','$xa','$one',1)")" == "notify/test|Test alert|Notify|$me|body,level,title" ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.finish('$xt','$xa','$one',1,true,0)")" == t ]]
echo 'PASS a test alert is one ordinary, named alert that also comes during quiet hours, and asking twice at once rings once'
# Two requests at the same moment. The second one waits for the first and returns its alert.
as_role fixture_tester_b "BEGIN; SELECT event_id FROM notify_access.send_test_alert('$xt','$xb'); SELECT pg_sleep(2); COMMIT;" > "$tmp/x-one" & a=$!
waitfor "$(sleeping fixture_tester_b)"
as_role fixture_tester_b "SELECT event_id FROM notify_access.send_test_alert('$xt','$xb')" > "$tmp/x-two" & b=$!
waitfor "$(blockedq fixture_tester_b)"; wait "$a"; wait "$b"
[[ "$(grep -c . "$tmp/x-two")" == 1 && "$(grep -cxFf "$tmp/x-two" "$tmp/x-one")" == 1 && "$(psql -Atc "SELECT count(*) FROM notify.event WHERE recipient='$xb'")" == 1 ]]
echo 'PASS two requests at the same moment make one alert'
xsources="SELECT string_agg(publisher_name||':'||topic||':'||enabled,',') FROM notify_access.list_delivery_consent('$xt','$xa',NULL,NULL,100)"
[[ "$(as_role fixture_tester_sources "$xsources")" == Home:home/door:false ]]
[[ "$(psql -Atc "SELECT string_agg(publisher||':'||publisher_name||':'||action||':'||during_quiet||':'||actor_name,',') FROM notify_access.delivery_consent_history WHERE tenant='$xt' AND recipient='$xa'")" == "$me:Notify:enabled:true:fixture_tester" ]]
door=$(psql -Atc "SELECT event_id FROM notify.publish('$xt','$xa','$xp','door','home/door','{}')")
[[ -z "$(xclaim | grep -F "$door")" ]]
echo 'PASS the consent covers Notify itself and no other source, is recorded once, and does not appear among the choices'
refused() { [[ "$(as_role "$1" "DO \$x\$ BEGIN PERFORM * FROM $2; RAISE EXCEPTION 'accepted'; EXCEPTION WHEN $3 THEN NULL; END \$x\$; SELECT 'refused'" | tail -1)" == refused ]] || { echo "FAILED accepted: $2"; exit 1; }; }
older() { psql -c "UPDATE notify.event SET created_at=created_at-interval '$1' WHERE tenant='$xt' AND recipient='$xa' AND publisher='$me'" >/dev/null; }
for i in {2..12}; do older '11 seconds'; [[ "$(as_role fixture_tester "SELECT created FROM $xsend")" == t ]]; done
older '11 seconds'; refused fixture_tester "$xsend" configuration_limit_exceeded
[[ "$(as_role fixture_tester_b "SELECT created FROM notify_access.send_test_alert('$xt','$xb')")" == f ]]
older '1 hour'; [[ "$(as_role fixture_tester "SELECT created FROM $xsend")" == t ]]
echo 'PASS at most twelve an hour for each person'
for who in fixture_tester_b fixture_tester_sources fixture_viewer fixture_publisher fixture_worker_b fixture_nogrant; do deny "$who" "PERFORM * FROM $xsend"; done
refused fixture_tester "notify_access.send_test_alert(NULL,'$xa')" invalid_parameter_value
if psql -c "UPDATE notify_access.publish_grant SET publisher='$me' WHERE tenant='$xt'" >/dev/null 2>&1; then echo 'FAILED: a login may publish as Notify'; exit 1; fi
psql -c "UPDATE notify_access.read_grant SET active=false WHERE role_name='fixture_tester'" >/dev/null
deny fixture_tester "PERFORM * FROM $xsend"
echo 'PASS only the person themself with device use may ask, and no login can publish as Notify'
psql -c "INSERT INTO notify_access.publisher_profile VALUES('$xn','$xp','NOTIFY'); UPDATE notify_access.read_grant SET active=true,tenant='$xn' WHERE role_name='fixture_tester'" >/dev/null
refused fixture_tester "notify_access.send_test_alert('$xn','$xa')" no_data_found
[[ "$(psql -Atc "SELECT (SELECT count(*) FROM notify.event WHERE tenant='$xn')||':'||(SELECT count(*) FROM notify_access.delivery_consent WHERE tenant='$xn')")" == 0:0 ]]
echo 'PASS a source of the operator with the same name is not imitated'
echo 'TEST_ALERT_FIXTURE_PASSED'
