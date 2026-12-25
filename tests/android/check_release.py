"""Checks the packaged release app, not its source: python3 check_release.py APK BUILD_TOOLS"""
import re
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
# Release builds shorten file names, so follow the manifest's reference to the real file.
reference = re.search(r"networkSecurityConfig\([^)]*\)=@(0x[0-9a-f]+)", manifest)
assert reference, "No network settings: Android's defaults would apply"
entry = aapt("resources").split("resource " + reference[1], 1)[1]
network = aapt("xmltree", "--file", re.search(r"\(file\) (\S+)", entry)[1])
for forbidden in (b"com/google/firebase", b"com/google/android/gms", b"org/unifiedpush"):
    assert forbidden not in code, f"Found {forbidden.decode()}"
assert re.search(r"cleartextTrafficPermitted\S*=\"?false", network) and "true" not in network, f"Unencrypted connections are allowed:\n{network}"
assert "certificates" not in network and "debug-overrides" not in network, "The release build trusts added certificates"
assert "com.goreecloud.notify.dev" not in manifest, "The development sign-in address is in the release build"
widgets = sum("android.appwidget.provider" in line for line in manifest.splitlines())
assert 1 <= widgets <= 5, f"{widgets} widgets, but one to five are required"
print(f"PASS {widgets} widgets")
print("PASS release app: expected permissions only, no backups, no push service, encrypted connections and built-in trust only")
