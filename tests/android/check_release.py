"""Checks the packaged release app, not its source: python3 check_release.py APK BUILD_TOOLS"""
import subprocess
import sys
import zipfile
from pathlib import Path

apk, tools = Path(sys.argv[1]), Path(sys.argv[2])


def aapt(*args):
    return subprocess.run([str(tools / "aapt2"), "dump", *args, str(apk)], check=True, capture_output=True, text=True).stdout


manifest = aapt("xmltree", "--file", "AndroidManifest.xml")
permissions = {line.split("'")[1] for line in aapt("permissions").splitlines() if line.startswith("uses-permission")}
expected = {"android.permission." + name for name in (
    "INTERNET", "ACCESS_NETWORK_STATE", "POST_NOTIFICATIONS", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_SPECIAL_USE",
    "RECEIVE_BOOT_COMPLETED", "WAKE_LOCK", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")}
# AndroidX adds one permission that only the app itself can hold.
extra = permissions - expected - {"com.goreecloud.notify.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
assert expected <= permissions and not extra, f"Unexpected permissions: {extra or expected - permissions}"
assert "debuggable" not in manifest, "Release build is debuggable"
assert "allowBackup(0x01010280)=false" in manifest, "Backups are allowed"

with zipfile.ZipFile(apk) as package:
    code = b"".join(package.read(name) for name in package.namelist() if name.endswith(".dex"))
    network = aapt("xmltree", "--file", "res/xml/network_security.xml") if "res/xml/network_security.xml" in package.namelist() else ""
for forbidden in (b"com/google/firebase", b"com/google/android/gms", b"org/unifiedpush"):
    assert forbidden not in code, f"Found {forbidden.decode()}"
assert "cleartextTrafficPermitted=false" in network, "Unencrypted connections are allowed"
assert "certificates" not in network and "debug-overrides" not in network, "The release build trusts added certificates"
assert "com.goreecloud.notify.dev" not in manifest, "The development sign-in address is in the release build"
print("PASS release app: expected permissions only, no backups, no push service, encrypted connections and built-in trust only")
