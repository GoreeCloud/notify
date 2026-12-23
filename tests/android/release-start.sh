#!/usr/bin/env bash
# Opens the release build once, because all other tests use the development build. Needs one running
# emulator, chosen with ANDROID_SERIAL. Signs a copy with a throwaway key and removes the app afterwards.
# Usage: bash tests/android/release-start.sh UNSIGNED_APK BUILD_TOOLS OUTPUT_DIRECTORY
set -euo pipefail
apk=$1; tools=$2; out=$3; mkdir -p "$out"
app=com.goreecloud.notify
[[ "${ANDROID_SERIAL:?}" == emulator-* ]] || { echo 'Only for emulators.'; exit 1; }
if adb shell pm list packages | tr -d '\r' | grep -x "package:$app" >/dev/null; then echo 'Notify is already installed here.'; exit 1; fi
work=$(mktemp -d)
trap 'adb uninstall "$app" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
keytool -genkeypair -storetype PKCS12 -keystore "$work/key.p12" -storepass throwaway -alias test -keyalg RSA -keysize 2048 -validity 1 -dname CN=NotifyReleaseStart >/dev/null 2>&1
"$tools/zipalign" -p 4 "$apk" "$work/app.apk"
"$tools/apksigner" sign --ks "$work/key.p12" --ks-pass pass:throwaway "$work/app.apk"
adb install "$work/app.apk" >/dev/null
adb shell am start -W -n "$app/.MainActivity" >/dev/null
for i in {1..20}; do
 # The screen can change while it is being read, so one failed look means nothing.
 adb shell uiautomator dump /data/local/tmp/window.xml >/dev/null 2>&1 || true
 if adb shell cat /data/local/tmp/window.xml 2>/dev/null | grep 'Connect to your server' >/dev/null; then
  adb exec-out screencap -p > "$out/release.png"
  echo 'PASS the release build opens'
  exit 0
 fi
 sleep 2
done
adb exec-out screencap -p > "$out/release.png" || true
adb logcat -d -s AndroidRuntime:E | tail -40
echo 'FAILED the release build did not open'
exit 1
