#!/usr/bin/env bash
# Runs the Android app against the server from serve.sh. Needs one running emulator, chosen
# with ANDROID_SERIAL, and APKs built with :app:assembleDebug :app:assembleDebugAndroidTest.
# Usage: bash tests/android/serve.sh 18080 18443 bash tests/android/e2e.sh OUTPUT_DIRECTORY
set -euo pipefail
# With pipefail, no grep -q after a pipe: it stops reading early, and the sender then counts as failed.
out=$1; mkdir -p "$out"
[[ "${ANDROID_SERIAL:?}" == emulator-* ]] || { echo 'Only for emulators: this erases the app.'; exit 1; }
apk="$(dirname "$0")/../../clients/android/app/build/outputs/apk"
app=com.goreecloud.notify.dev
config() { python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$NOTIFY_CONFIG" "$1"; }
# The emulator trusts the throwaway certificates, as a person would by installing one. Needs root,
# which emulator images without the Play Store allow.
adb root >/dev/null; adb wait-for-device
name="$(openssl x509 -noout -subject_hash_old -in "$NOTIFY_CA").0"
adb push "$NOTIFY_CA" "/data/local/tmp/$name" >/dev/null
adb shell "mkdir -p /data/misc/user/0/cacerts-added && cp /data/local/tmp/$name /data/misc/user/0/cacerts-added/ && chown -R system:system /data/misc/user/0/cacerts-added && chmod 755 /data/misc/user/0/cacerts-added && chmod 644 /data/misc/user/0/cacerts-added/$name && restorecon -R /data/misc/user/0/cacerts-added"
# The browser's own welcome screens are not part of this test.
adb shell pm list packages | tr -d '\r' | grep -x package:com.android.chrome >/dev/null
adb shell "echo '_ --disable-fre --no-first-run --no-default-browser-check' > /data/local/tmp/chrome-command-line && chmod 644 /data/local/tmp/chrome-command-line"
adb shell am set-debug-app --persistent com.android.chrome
adb uninstall "$app" >/dev/null 2>&1 || true
adb install -r "$apk/debug/app-debug.apk" >/dev/null
adb install -r "$apk/androidTest/debug/app-debug-androidTest.apk" >/dev/null
run() {
 local log="$out/$1.txt"; shift
 adb shell am instrument -w -e port "$NOTIFY_PORT" -e identityPort "$IDENTITY_PORT" -e publisherSecret "$(config publisherSecret)" \
  -e password "$(config password)" -e person "$(config owner)" -e appRecord "$(config appRecord)" -e adminPassword "$(config adminPassword)" "$@" \
  "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' > "$log"
 grep -v 'INSTRUMENTATION_STATUS' "$log" | tail -25
 # An app that crashes still ends with exit code 0, so read the result itself.
 grep -Eq '^OK \([1-9][0-9]* tests?\)' "$log"
}
pull() {
 adb pull "/sdcard/Android/data/$app/files" "$out" >/dev/null 2>&1 || true
 # Starts, crashes and freezes only. The app itself writes no log.
 adb logcat -d -s ActivityTaskManager:I ActivityManager:I AndroidRuntime:E 2>/dev/null | grep -i 'notify\|anr\|crash\|FATAL' > "$out/phone-log.txt" || true
}
trap pull EXIT
t=com.goreecloud.notify.EndToEndTest
run storage -e class com.goreecloud.notify.StorageTest
gallery=0
run gallery -e class com.goreecloud.notify.WidgetGalleryTest || gallery=1
run alerts -e class "$t#alertsReachThePhone"
# The second sign-in allows notifications in the guide. The first one refused them there.
if [[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 33 ]]; then
 adb shell pm revoke "$app" android.permission.POST_NOTIFICATIONS
 adb shell pm clear-permission-flags "$app" android.permission.POST_NOTIFICATIONS user-set user-fixed
fi
run prepare -e restart 1 -e class "$t#prepareRestart"
# The test runner force-stops the app. Open it once, as a person would, then restart the phone.
adb shell am start -W -n "$app/com.goreecloud.notify.MainActivity" >/dev/null
sleep 5
adb reboot
adb wait-for-device
for i in {1..90}; do [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && break; sleep 2; done
started=0
for i in {1..60}; do
 if adb shell dumpsys activity services "$app" | grep 'isForeground=true' >/dev/null; then started=1; break; fi
 sleep 2
done
[[ "$started" == 1 ]] || { echo 'FAILED the receiver did not start after a restart'; exit 1; }
echo 'PASS the receiver started by itself after a restart'
# Publish from this computer: opening the app or a test would hide a receiver that never came back.
bearer=$(curl -fsS --cacert "$NOTIFY_CA" "https://localhost:$IDENTITY_PORT/realms/family/protocol/openid-connect/token" --data @<(printf 'grant_type=client_credentials&scope=notify.events.publish&client_id=fixture-publisher&client_secret=%s' "$(config publisherSecret)") | python3 -c 'import json,sys;print(json.load(sys.stdin)["access_token"])')
curl -fsS --cacert "$NOTIFY_CA" -o /dev/null -X POST "https://localhost:$NOTIFY_PORT/v1/notifications" -H "Idempotency-Key: restart" -H 'Content-Type: application/json' \
 --config <(printf 'header = "Authorization: Bearer %s"\n' "$bearer") --data '{"topic":"alerts/front-door","payload":{"title":"After restart"}}'
shown=0
for i in {1..45}; do
 if adb shell dumpsys notification --noredact | grep 'After restart' >/dev/null; then shown=1; break; fi
 sleep 2
done
[[ "$shown" == 1 ]] || { echo 'FAILED no notification after a restart'; exit 1; }
echo 'PASS an alert arrived after the restart without opening the app'
# Everything else was still checked, so that one run shows all that is wrong.
[[ "$gallery" == 0 ]] || { echo "FAILED widgets, see gallery.txt"; exit 1; }
echo 'ANDROID_END_TO_END_PASSED'
