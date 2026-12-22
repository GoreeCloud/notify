#!/usr/bin/env bash
# Runs the Android app against the server from serve.sh. Needs one running emulator, chosen
# with ANDROID_SERIAL, and APKs built with :app:assembleDebug :app:assembleDebugAndroidTest.
# Usage: bash tests/android/serve.sh 18080 bash tests/android/e2e.sh OUTPUT_DIRECTORY
set -euo pipefail
out=$1; mkdir -p "$out"
[[ "${ANDROID_SERIAL:?}" == emulator-* ]] || { echo 'Only for emulators: this erases the app.'; exit 1; }
apk="$(dirname "$0")/../../clients/android/app/build/outputs/apk"
app=com.goreecloud.notify.dev
token() { python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$NOTIFY_TOKENS" "$1"; }
adb uninstall "$app" >/dev/null 2>&1 || true
adb install -r "$apk/debug/app-debug.apk" >/dev/null
adb install -r "$apk/androidTest/debug/app-debug-androidTest.apk" >/dev/null
run() {
 local log="$out/$1.txt"; shift
 adb shell am instrument -w -e port "$NOTIFY_PORT" -e owner "$(token owner)" -e publisher "$(token publisher)" "$@" \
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
run alerts -e class "$t#alertsReachThePhone"
run prepare -e restart 1 -e class "$t#prepareRestart"
# The test runner force-stops the app. Open it once, as a person would, then restart the phone.
adb shell am start -W -n "$app/com.goreecloud.notify.MainActivity" >/dev/null
sleep 5
adb reboot
adb wait-for-device
for i in {1..90}; do [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && break; sleep 2; done
started=0
for i in {1..60}; do
 if adb shell dumpsys activity services "$app" | grep -q 'isForeground=true'; then started=1; break; fi
 sleep 2
done
[[ "$started" == 1 ]] || { echo 'FAILED the receiver did not start after a restart'; exit 1; }
echo 'PASS the receiver started by itself after a restart'
# Publish from this computer: opening the app or a test would hide a receiver that never came back.
curl -fsS -o /dev/null -X POST "http://127.0.0.1:$NOTIFY_PORT/v1/notifications" -H "Idempotency-Key: restart" -H 'Content-Type: application/json' \
 --config <(printf 'header = "Authorization: Bearer %s"\n' "$(token publisher)") --data '{"topic":"alerts/front-door","payload":{"title":"After restart"}}'
shown=0
for i in {1..45}; do
 if adb shell dumpsys notification --noredact | grep -q 'After restart'; then shown=1; break; fi
 sleep 2
done
[[ "$shown" == 1 ]] || { echo 'FAILED no notification after a restart'; exit 1; }
echo 'PASS an alert arrived after the restart without opening the app'
echo 'ANDROID_END_TO_END_PASSED'
