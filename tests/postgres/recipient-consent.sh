# Disposable fixture only. Sourced after legacy-claim.sh; applies migration 006.
ct=00000000-0000-0000-0000-000000000850
cr=00000000-0000-0000-0000-000000000851
cx=00000000-0000-0000-0000-000000000859
ca=00000000-0000-0000-0000-00000000085a
cb=00000000-0000-0000-0000-00000000085b
cn=00000000-0000-0000-0000-00000000085c
snapshot() { psql -Atc "SELECT (SELECT md5(string_agg(c::text,'|' ORDER BY c::text)) FROM notify_access.delivery_consent c)||(SELECT md5(string_agg(o::text,'|' ORDER BY event_id)) FROM notify.outbox o)||(SELECT md5(string_agg(e::text,'|' ORDER BY event_id)) FROM notify.event e)"; }
before=$(snapshot)
psql < storage/postgres/006-recipient-consent.sql
[[ "$(snapshot)" == "$before" ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.read_grant WHERE manage_consent")" == 0 ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.delivery_consent_history")" == 0 ]]
echo 'PASS migration 006 changes no consent, event or outbox row and grants consent management to nobody'
psql >/dev/null <<SQL
CREATE ROLE fixture_manager LOGIN IN ROLE notify_recipient;
CREATE ROLE fixture_viewer LOGIN IN ROLE notify_recipient;
INSERT INTO notify_access.read_grant(role_oid,role_name,tenant,recipient,active,manage_consent)
 SELECT oid,rolname,'$ct','$cr',true,rolname='fixture_manager' FROM pg_roles WHERE rolname IN ('fixture_manager','fixture_viewer');
INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'$ct',true FROM pg_roles WHERE rolname='fixture_worker_b';
INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent)
 SELECT oid,rolname,'$ct','$cr',v.topic,v.pub::uuid,v.active,true FROM pg_roles CROSS JOIN (VALUES
  ('alerts/security','$ca',true),('alerts/other','$ca',true),('alerts/withdrawn','$ca',false),('alerts/unnamed','$cn',true)) v(topic,pub,active)
 WHERE rolname='fixture_publisher';
INSERT INTO notify_access.publish_grant(role_oid,role_name,tenant,recipient,topic,publisher,active,consent)
 SELECT oid,rolname,'$ct','$cr','alerts/security','$cb',true,true FROM pg_roles WHERE rolname='fixture_nogrant';
INSERT INTO notify_access.publisher_profile VALUES('$ct','$ca','Home Backup'),('$ct','$cb','Door Camera');
SQL
badname() { if psql -c "INSERT INTO notify_access.publisher_profile VALUES('$ct','$cn',$1)" >/dev/null 2>&1; then echo "FAILED unsafe name accepted: $1"; exit 1; fi; }
badname "''"; badname "' Padded'"; badname "repeat('x',81)"; badname "E'Two\nlines'"; badname "U&'Home\200BBackup'"; badname "U&'\202EpukcaB'"
badname "'home backup'"; badname "U&'\FF28ome Backup'"; badname "U&'Cafe\0301'"
echo 'PASS publisher names reject blank, padded, long, invisible, reordered, unnormalized and duplicate-looking values'
setc() { echo "notify_access.set_delivery_consent('$ct','$cr','$1','$2',$3)"; }
listc="notify_access.list_delivery_consent('$ct','$cr',NULL,NULL,100)"
[[ "$(as_role fixture_manager "SELECT publisher_name||':'||topic||':'||enabled||':'||can_enable FROM $listc WHERE publisher_name IS NOT NULL")" == $'Home Backup:alerts/other:false:true\nHome Backup:alerts/security:false:true\nDoor Camera:alerts/security:false:true' ]]
[[ "$(as_role fixture_manager "SELECT topic||':'||can_enable FROM $listc WHERE publisher_name IS NULL")" == 'alerts/unnamed:false' ]]
paged=""; cp=NULL; ctop=NULL
for i in 1 2 3 4; do
 row=$(as_role fixture_manager "SELECT publisher||' '||topic FROM notify_access.list_delivery_consent('$ct','$cr',$cp,$ctop,1)"); paged+="$row"$'\n'; cp="'${row% *}'"; ctop="'${row#* }'"
done
[[ "$paged" == "$(as_role fixture_manager "SELECT publisher||' '||topic FROM $listc")"$'\n' ]]
[[ -z "$(as_role fixture_manager "SELECT * FROM notify_access.list_delivery_consent('$ct','$cr',$cp,$ctop,1)")" ]]
echo 'PASS listing shows named publishers per topic, hides withdrawn sources and pages without gaps or repeats'
for role in fixture_viewer fixture_reader fixture_publisher fixture_worker_b fixture_nogrant; do
 deny "$role" "PERFORM * FROM $listc"; deny "$role" "PERFORM * FROM $(setc $ca alerts/security true)"; deny "$role" "PERFORM * FROM $(setc $ca alerts/security false)"
done
deny fixture_manager "PERFORM * FROM notify_access.set_delivery_consent('$ct','$cx','$ca','alerts/security',true)"
deny fixture_manager "PERFORM * FROM notify_access.list_delivery_consent('$cx','$cr',NULL,NULL,10)"
for t in delivery_consent delivery_consent_history publisher_profile; do deny fixture_manager "PERFORM * FROM notify_access.$t"; done
deny fixture_manager "UPDATE notify_access.delivery_consent SET enabled=true"
deny fixture_manager "INSERT INTO notify_access.publisher_profile VALUES('$ct','$cn','Spoof')"
deny fixture_manager "UPDATE notify_access.read_grant SET manage_consent=true"
echo 'PASS only an explicit consent manager for the exact recipient can list or change consent'
unavailable() { if as_role fixture_manager "SELECT * FROM $(setc "$1" "$2" true)" > "$tmp/unavailable" 2>&1; then echo "FAILED enabled $2"; exit 1; fi; grep -q 'consent source unavailable' "$tmp/unavailable"; }
unavailable $ca alerts/withdrawn; unavailable $cn alerts/unnamed; unavailable $cx alerts/security; unavailable $cb alerts/other
[[ "$(as_role fixture_manager "SELECT coalesce(publisher_name,'-')||':'||enabled||':'||changed FROM $(setc $cb alerts/security false)")" == '-:false:false' ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify_access.delivery_consent WHERE tenant='$ct'")" == 0 ]]
echo 'PASS unknown, withdrawn and unnamed publishers give one answer and leave no record'
pubas() { psql -Atc "SELECT event_id FROM notify.publish('$ct','$cr','$1','$2','alerts/security','{\"m\":\"$2\"}')"; }
claimc() { as_role fixture_worker_b "SELECT event_id||':'||generation FROM notify_access.claim_delivery('$ct',30)"; }
early=$(pubas $ca early)
granted=$(as_role fixture_manager "SELECT publisher_name||':'||enabled||':'||changed||':'||allow_since FROM $(setc $ca alerts/security true)")
[[ "$granted" == 'Home Backup:true:true:'* ]]
[[ "$(as_role fixture_manager "SELECT publisher_name||':'||enabled||':'||changed||':'||allow_since FROM $(setc $ca alerts/security true)")" == "${granted/true:true/true:false}" ]]
[[ -z "$(claimc)" ]]
otherpub=$(pubas $cb otherpub); now_a=$(pubas $ca now)
[[ "$(claimc)" == "$now_a:1" ]]
[[ -z "$(claimc)" ]]
[[ "$(psql -Atc "SELECT count(*) FROM notify.outbox WHERE event_id IN ('$early','$otherpub') AND state='pending' AND attempts=0")" == 2 ]]
echo 'PASS granting covers one publisher from now on; earlier events and other publishers on the topic stay held'
prep="notify_access.prepare_delivery('$ct','$cr','$now_a',1)"
[[ "$(as_role fixture_worker_b "SELECT payload->>'m' FROM $prep")" == now ]]
[[ "$(as_role fixture_manager "SELECT enabled||':'||changed||':'||(allow_since IS NULL) FROM $(setc $ca alerts/security false)")" == 'false:true:true' ]]
[[ -z "$(as_role fixture_worker_b "SELECT * FROM $prep")" ]]
as_role fixture_manager "SELECT 1 FROM $(setc $ca alerts/security true)" >/dev/null
[[ -z "$(as_role fixture_worker_b "SELECT * FROM $prep")" ]]
[[ -z "$(claimc)" ]]
echo 'PASS revoking stops a leased event before its content is released; granting again does not revive it'
waitfor() { local i; for i in {1..40}; do [[ "$(psql -Atc "$1")" == 1 ]] && return 0; sleep .1; done; echo "FAILED never observed: $1"; exit 1; }
sleeping() { echo "SELECT count(*) FROM pg_stat_activity WHERE usename='$1' AND wait_event='PgSleep'"; }
blockedq() { echo "SELECT count(*) FROM pg_stat_activity WHERE usename='$1' AND cardinality(pg_blocking_pids(pid))>0"; }
race=$(pubas $ca race); [[ "$(claimc)" == "$race:1" ]]
rprep="notify_access.prepare_delivery('$ct','$cr','$race',1)"
as_role fixture_worker_b "BEGIN; SELECT payload->>'m' FROM $rprep; SELECT pg_sleep(2); COMMIT;" > "$tmp/c-admitted" & a=$!
waitfor "$(sleeping fixture_worker_b)"
as_role fixture_manager "SELECT changed FROM $(setc $ca alerts/security false)" > "$tmp/c-revoke" & b=$!
waitfor "$(blockedq fixture_manager)"; wait "$a"; wait "$b"
grep -qx race "$tmp/c-admitted"; grep -qx t "$tmp/c-revoke"
[[ -z "$(as_role fixture_worker_b "SELECT * FROM $rprep")" ]]
as_role fixture_manager "SELECT 1 FROM $(setc $ca alerts/security true)" >/dev/null
race2=$(pubas $ca race2); [[ "$(claimc)" == "$race2:1" ]]
as_role fixture_manager "BEGIN; SELECT changed FROM $(setc $ca alerts/security false); SELECT pg_sleep(2); COMMIT;" >/dev/null & a=$!
waitfor "$(sleeping fixture_manager)"
as_role fixture_worker_b "SELECT * FROM notify_access.prepare_delivery('$ct','$cr','$race2',1)" > "$tmp/c-denied" & b=$!
waitfor "$(blockedq fixture_worker_b)"; wait "$a"; wait "$b"
[[ ! -s "$tmp/c-denied" ]]
echo 'PASS recipient revocation races content release in both orders; a committed revocation always wins'
changes() { psql -Atc "SELECT count(*) FROM notify_access.delivery_consent_history WHERE tenant='$ct'"; }
n=$(changes)
as_role fixture_manager "BEGIN; SELECT changed FROM $(setc $cb alerts/security true); SELECT pg_sleep(2); COMMIT;" > "$tmp/c-one" & a=$!
waitfor "$(sleeping fixture_manager)"
as_role fixture_manager "SELECT changed FROM $(setc $cb alerts/security true)" > "$tmp/c-two" & b=$!
waitfor "$(blockedq fixture_manager)"; wait "$a"; wait "$b"
grep -qx t "$tmp/c-one"; grep -qx f "$tmp/c-two"; [[ "$(changes)" == $((n+1)) ]]
echo 'PASS simultaneous grants record one change'
psql -c "UPDATE notify_access.publisher_profile SET display_name='Porch Camera' WHERE publisher='$cb'" >/dev/null
psql -c "UPDATE notify_access.publish_grant SET active=false WHERE publisher='$cb'" >/dev/null
[[ "$(as_role fixture_manager "SELECT publisher_name||':'||enabled||':'||can_enable FROM $listc WHERE publisher='$cb'")" == 'Porch Camera:true:false' ]]
[[ "$(as_role fixture_manager "SELECT enabled||':'||changed FROM $(setc $cb alerts/security false)")" == 'false:true' ]]
psql -c "UPDATE notify_access.delivery_consent SET enabled=enabled WHERE publisher='$cb'; DELETE FROM notify_access.delivery_consent WHERE publisher='$cb'" >/dev/null
[[ "$(psql -Atc "SELECT publisher_name||':'||action||':'||actor_name FROM notify_access.delivery_consent_history WHERE publisher='$cb' ORDER BY change_id")" == $'Door Camera:enabled:fixture_manager\nPorch Camera:disabled:fixture_manager\nPorch Camera:removed:postgres' ]]
[[ "$(psql -Atc "SELECT has_table_privilege('notify_access_owner','notify_access.delivery_consent_history','UPDATE') OR has_table_privilege('notify_access_owner','notify_access.delivery_consent_history','DELETE')")" == f ]]
echo 'PASS history records the shown name, the actor and administrator changes; withdrawn publishers can still be revoked'
[[ "$(as_role fixture_viewer "SELECT string_agg(coalesce(publisher_name,'-')||':'||seq,',' ORDER BY seq) FROM notify_access.replay('$ct','$cr',0,2)")" == 'Home Backup:1,Porch Camera:2' ]]
psql -c "UPDATE notify_access.read_grant SET manage_consent=false WHERE role_name='fixture_manager'" >/dev/null
deny fixture_manager "PERFORM * FROM $listc"
[[ "$(as_role fixture_manager "SELECT count(*) FROM notify_access.replay('$ct','$cr',0,100)")" == 5 ]]
echo 'PASS replay names each publisher; withdrawing consent management keeps inbox access'
echo 'RECIPIENT_CONSENT_FIXTURE_PASSED'
