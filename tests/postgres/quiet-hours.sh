# Disposable fixture only. Sourced after the earlier fixtures; applies migration 012.
ut=00000000-0000-0000-0000-0000000008c0
ur=00000000-0000-0000-0000-0000000008c1
uo=00000000-0000-0000-0000-0000000008c9
up=00000000-0000-0000-0000-0000000008c2
urows() { psql -Atc "SELECT (SELECT md5(string_agg(o::text,'|' ORDER BY event_id)) FROM notify.outbox o)||(SELECT md5(string_agg(concat_ws(',',tenant,recipient,publisher,topic,enabled,allow_since),'|' ORDER BY tenant,recipient,publisher,topic)) FROM notify_access.delivery_consent)||(SELECT md5(string_agg(concat_ws(',',change_id,action,publisher_name),'|' ORDER BY change_id)) FROM notify_access.delivery_consent_history)"; }
before=$(urows)
psql < storage/postgres/012-quiet-hours.sql
[[ "$(urows)" == "$before" ]]
[[ "$(psql -Atc "SELECT (SELECT count(*) FROM notify_access.quiet_hours)||':'||(SELECT count(*) FROM notify_access.delivery_consent WHERE during_quiet)||':'||(SELECT count(*) FROM notify_access.delivery_consent_history WHERE during_quiet IS NOT NULL)")" == 0:0:0 ]]
[[ "$(psql -Atc "SELECT bool_and(has_function_privilege('notify_worker',f,'EXECUTE') AND NOT has_function_privilege('notify_recipient',f,'EXECUTE') AND NOT has_function_privilege('notify_publisher',f,'EXECUTE')) FROM unnest(ARRAY['notify_access.claim_delivery(uuid,integer)','notify_access.claim_delivery(uuid,integer,uuid[])','notify_access.prepare_delivery(uuid,uuid,uuid,bigint)']) f")" == t ]]
[[ "$(psql -Atc "SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='notify_access' AND (pg_get_userbyid(p.proowner)<>'notify_access_owner' OR has_function_privilege('public',p.oid,'EXECUTE'))")" == 0 ]]
echo 'PASS migration 012 changes no event, consent or history entry, and nobody has quiet hours yet'
# Fixed moments, so that the result does not depend on when the test runs.
quiet() { psql -Atc "SELECT string_agg(CASE WHEN notify_access.is_quiet($1,$2,'$3',a::timestamptz) THEN 'q' ELSE '-' END,'' ORDER BY o) FROM unnest(ARRAY[$4]) WITH ORDINALITY v(a,o)"; }
# 22:00 to 07:00 in Chicago, in winter (UTC-6) and in summer (UTC-5).
[[ "$(quiet 1320 420 America/Chicago "'2026-01-15 03:59:59Z','2026-01-15 04:00Z','2026-01-15 12:59:59Z','2026-01-15 13:00Z'")" == -qq- ]]
[[ "$(quiet 1320 420 America/Chicago "'2026-07-15 02:59:59Z','2026-07-15 03:00Z','2026-07-15 11:59:59Z','2026-07-15 12:00Z'")" == -qq- ]]
# The nights when the clocks change: 7:00 local time is 12:00Z after the spring change, 13:00Z after the autumn one.
[[ "$(quiet 1320 420 America/Chicago "'2026-03-08 04:00Z','2026-03-08 11:59Z','2026-03-08 12:00Z','2026-11-01 12:59Z','2026-11-01 13:00Z'")" == qq-q- ]]
[[ "$(quiet 780 840 Asia/Kolkata "'2026-01-15 07:29Z','2026-01-15 07:30Z','2026-01-15 08:29Z','2026-01-15 08:30Z'")" == -qq- ]]
[[ "$(quiet 0 1439 UTC "'2026-01-15 00:00Z','2026-01-15 23:58Z','2026-01-15 23:59Z'")" == qq- ]]
[[ "$(quiet 1320 420 Gone/Forever "'2026-01-15 04:00Z'")" == - ]]
echo 'PASS quiet hours follow local time over midnight, half-hour zones and both clock changes; a lost zone is never quiet'
psql >/dev/null <<SQL
CREATE ROLE fixture_sleeper LOGIN IN ROLE notify_recipient;
CREATE ROLE fixture_awake LOGIN IN ROLE notify_recipient;
INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,manage_consent)
 SELECT oid,rolname,'$ut',CASE rolname WHEN 'fixture_awake' THEN '$uo' ELSE '$ur' END::uuid,true,rolname<>'fixture_viewer' FROM pg_roles WHERE rolname IN ('fixture_sleeper','fixture_awake','fixture_viewer');
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$ut',true FROM pg_roles WHERE rolname='fixture_worker_b';
INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent)
 SELECT oid,rolname,'$ut',v.r::uuid,v.topic,'$up',true,true FROM pg_roles CROSS JOIN (VALUES ('$ur','home/laundry'),('$ur','home/smoke'),('$uo','home/laundry')) v(r,topic) WHERE rolname='fixture_publisher';
INSERT INTO notify_access.publisher_profile VALUES('$ut','$up','Home');
SQL
setq() { as_role "${4:-fixture_sleeper}" "SELECT notify_access.set_quiet_hours('$ut','$ur',$1,$2,$3)"; }
getq() { as_role fixture_sleeper "SELECT starts||':'||ends||':'||zone||':'||quiet_now FROM notify_access.get_quiet_hours('$ut','$ur')"; }
uset() { echo "notify_access.set_delivery_consent('$ut','$ur','$up','$1',$2)"; }
upub() { psql -Atc "SELECT event_id FROM notify.publish('$ut','${3:-$ur}','$up','$1','$2','{\"m\":\"$1\"}')"; }
uclaim() { as_role fixture_worker_b "SELECT event_id FROM notify_access.claim_delivery('$ut',30,ARRAY['$ur','$uo']::uuid[])"; }
uany() { as_role fixture_worker_b "SELECT event_id FROM notify_access.claim_delivery('$ut',30)"; }
ustate() { psql -Atc "SELECT state||attempts||':'||generation FROM notify.outbox WHERE event_id='$1'"; }
# Minutes after midnight in UTC, relative to now. Both ends stay an hour away from this moment.
minute() { psql -Atc "SELECT (extract(hour FROM t)*60+extract(minute FROM t))::int FROM (SELECT clock_timestamp() AT TIME ZONE 'UTC'+interval '$1 minutes') v(t)"; }
[[ -z "$(getq)" ]]
as_role fixture_sleeper "SELECT 1 FROM $(uset home/laundry true); SELECT 1 FROM $(uset home/smoke 'true,true')" >/dev/null
as_role fixture_awake "SELECT 1 FROM notify_access.set_delivery_consent('$ut','$uo','$up','home/laundry',true)" >/dev/null
[[ "$(as_role fixture_sleeper "SELECT string_agg(topic||':'||enabled||':'||during_quiet,',' ORDER BY topic) FROM notify_access.list_delivery_consent('$ut','$ur',NULL,NULL,100)")" == home/laundry:true:false,home/smoke:true:true ]]
[[ "$(setq "$(minute -60)" "$(minute 60)" "'UTC'")" == t ]]
[[ "$(getq)" == *:*:UTC:true ]]
laundry=$(upub laundry home/laundry); smoke=$(upub smoke home/smoke); other=$(upub other home/laundry "$uo")
got=$(uclaim; uclaim; uclaim)
[[ "$(sort <<<"$got")" == "$(printf '%s\n' "$smoke" "$other" | sort)" ]]
[[ -z "$(uany)" && "$(ustate "$laundry")" == pending0:0 ]]
[[ "$(as_role fixture_worker_b "SELECT payload->>'m' FROM notify_access.prepare_delivery('$ut','$ur','$smoke',1)")" == smoke ]]
[[ "$(as_role fixture_viewer "SELECT count(*) FROM notify_access.replay('$ut','$ur',0,10)")" == 2 ]]
echo 'PASS in quiet hours an ordinary alert waits without losing an attempt, stays readable, and holds back neither an allowed source nor another person'
[[ "$(setq "$(minute 60)" "$(minute 120)" "'UTC'")" == f ]]
[[ "$(uclaim)" == "$laundry" && "$(ustate "$laundry")" == leased1:1 ]]
echo 'PASS the waiting alert is delivered once quiet hours are over'
# Quiet hours that begin between the claim and the handover.
setq "$(minute -60)" "$(minute 60)" "'UTC'" >/dev/null
[[ -z "$(as_role fixture_worker_b "SELECT * FROM notify_access.prepare_delivery('$ut','$ur','$laundry',1)")" ]]
[[ "$(as_role fixture_worker_b "SELECT notify_access.release_delivery('$ut','$ur','$laundry',1)")" == t && "$(ustate "$laundry")" == pending0:1 ]]
[[ -z "$(uclaim)" ]]
psql -c "UPDATE notify_access.quiet_hours SET zone='Gone/Forever' WHERE tenant='$ut'" >/dev/null
[[ "$(getq)" == *:Gone/Forever:false && "$(uclaim)" == "$laundry" ]]
as_role fixture_worker_b "SELECT notify_access.release_delivery('$ut','$ur','$laundry',2)" >/dev/null
setq "$(minute -60)" "$(minute 60)" "'UTC'" >/dev/null
[[ "$(as_role fixture_sleeper "SELECT notify_access.clear_quiet_hours('$ut','$ur')")" == t && "$(as_role fixture_sleeper "SELECT notify_access.clear_quiet_hours('$ut','$ur')")" == f ]]
[[ -z "$(getq)" && "$(psql -Atc "SELECT count(*) FROM notify_access.quiet_hours")" == 0 && "$(uclaim)" == "$laundry" ]]
echo 'PASS quiet hours that begin late still hold the content back, a lost zone does not lose alerts, and turning them off deletes the times'
uhist() { psql -Atc "SELECT string_agg(action||':'||coalesce(during_quiet::text,'-'),',' ORDER BY change_id) FROM notify_access.delivery_consent_history WHERE tenant='$ut' AND recipient='$ur' AND topic='$1'"; }
since() { psql -Atc "SELECT allow_since FROM notify_access.delivery_consent WHERE tenant='$ut' AND recipient='$ur' AND topic='$1'"; }
say() { as_role fixture_sleeper "SELECT enabled||':'||changed||':'||during_quiet FROM $1"; }
s=$(since home/laundry)
[[ "$(say "$(uset home/laundry 'true,true')")" == true:true:true && "$(say "$(uset home/laundry 'true,true')")" == true:false:true ]]
[[ "$(say "$(uset home/laundry true)")" == true:false:true && "$(say "$(uset home/laundry 'true,false')")" == true:true:false ]]
[[ "$(since home/laundry)" == "$s" ]]
[[ "$(say "$(uset home/smoke false)")" == false:true:false && "$(say "$(uset home/smoke true)")" == true:true:false ]]
[[ "$(uhist home/laundry)" == enabled:false,enabled:true,enabled:false && "$(uhist home/smoke)" == enabled:true,disabled:false,enabled:false ]]
echo 'PASS the choice for one source keeps the start of its consent, is recorded, and does not survive a revocation'
invalid() { code=$(as_role fixture_sleeper "DO \$x\$ BEGIN PERFORM * FROM $1; RAISE EXCEPTION 'accepted'; EXCEPTION WHEN invalid_parameter_value THEN NULL; END \$x\$; SELECT 'rejected'" | tail -1); [[ "$code" == rejected ]] || { echo "FAILED accepted: $1"; exit 1; }; }
for bad in "-1,60,'UTC'" "0,1440,'UTC'" "60,60,'UTC'" "NULL,60,'UTC'" "0,NULL,'UTC'" "0,60,NULL" "0,60,''" "0,60,'america/chicago'" "0,60,'CST6CDT'" "0,60,'Etc/GMT+6'" "0,60,'Mars/Base'" \
 "0,60,'posix/America/Chicago'" "0,60,'+06'" "0,60,E'UTC\n'" "0,60,repeat('A',65)"; do invalid "notify_access.set_quiet_hours('$ut','$ur',$bad)"; done
invalid "$(uset home/laundry 'false,true')"
for who in fixture_viewer fixture_awake fixture_publisher fixture_worker_b fixture_nogrant; do
 deny "$who" "PERFORM * FROM notify_access.get_quiet_hours('$ut','$ur')"; deny "$who" "PERFORM notify_access.set_quiet_hours('$ut','$ur',0,60,'UTC')"; deny "$who" "PERFORM notify_access.clear_quiet_hours('$ut','$ur')"
done
for t in 'SELECT count(*) FROM notify_access.quiet_hours' 'DELETE FROM notify_access.quiet_hours'; do deny fixture_sleeper "${t/SELECT/PERFORM}"; done
deny fixture_sleeper "PERFORM notify_access.quiet_recipients('$ut',NULL)"
psql -c "UPDATE notify_access.read_grant SET active=false WHERE role_name='fixture_sleeper'" >/dev/null
deny fixture_sleeper "PERFORM * FROM notify_access.get_quiet_hours('$ut','$ur')"
echo 'PASS impossible times, unknown or fixed-offset zones and everyone but the person themself are refused'
echo 'QUIET_HOURS_FIXTURE_PASSED'
