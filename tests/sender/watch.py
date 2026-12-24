#!/usr/bin/env python3
"""The watcher with a made-up monitor and a made-up gc-notify. Needs only Python."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

TOOL = Path(__file__).resolve().parents[2] / "clients/sender/gc_notify_watch.py"
work = Path(tempfile.mkdtemp())
state, memory, sender, sent, answer = work / "state.json", work / "own/memory.json", work / "gc-notify", work / "sent", work / "answer"
sender.write_text(f"import sys, json\nopen({str(sent)!r}, 'a').write(json.dumps(sys.argv[1:]) + '\\n')\nsys.exit(int(open({str(answer)!r}).read()))\n")
answer.write_text("0")
checks = 0


def run(found, seen=0, back=None):
    """One look. `back` makes an earlier look older by that many seconds. Returns level, title and body, or None."""
    if found is not None:
        state.write_text(found if found.startswith("{") else json.dumps({"latched": found, "last_sample": int(time.time()) - seen}))
    if back:
        memory.write_text(json.dumps({k: v - back if k.endswith("since") and v else v for k, v in json.loads(memory.read_text()).items()}))
    sent.unlink(missing_ok=True)
    done = subprocess.run([sys.executable, "-I", "-B", str(TOOL), "--state", str(state), "--name", "Attic server", "--memory", str(memory), "--sender", str(sender)], capture_output=True, text=True, timeout=30)
    assert "Traceback" not in done.stderr, done.stderr
    lines = sent.read_text().splitlines() if sent.exists() else []
    assert len(lines) < 2
    said = dict(zip(*[iter(json.loads(lines[0])[1:])] * 2)) if lines else None
    assert said is None or said["--topic"] == "servers/offline"
    return (said["--level"], said["--title"], said["--body"]) if said else None


def check(value, label):
    global checks
    assert value, "FAIL " + label
    checks += 1
    print("PASS watch " + label)


check(run("online") is None and run("online") is None, "a computer that is online causes no alert, also the first time")
first = run("offline")
check(first[:2] == ("critical", "Attic server is offline") and "power" in first[2], "an outage is a critical alert")
check(not re.search(r"\d:\d\d|\b[AP]M\b", first[2]), "it names no clock time, which would be wrong in another time zone")
check(run("offline") is None and run("offline", back=3600) is None, "it is told once, however long it lasts")
check(run("online", back=2400) == ("info", "Attic server is back online", "It was offline for about 100 minutes."), "the end is told, with how long it took")
check(run("online") is None, "and only once")
answer.write_text("1")
check(run("offline") is not None and run("offline") is not None, "an alert that gc-notify refused is tried again")
answer.write_text("75")
check(run("offline") is not None and run("offline") is None, "an alert that gc-notify keeps for later is not repeated")
answer.write_text("0")
check(run("online")[2] == "It was offline for about a minute.", "a short outage is called a minute")
check(run("online", seen=3600) is None and run("online", seen=3600) is None, "an old state is not believed, but does not alarm at once")
check(run("offline", seen=3600, back=1000)[0] == "warning" and run("offline", seen=3600, back=9000) is None, "a monitor that stopped is told once, after 15 minutes")
check(run("online")[1] == "Attic server is being watched again" and run("online") is None, "and when it works again")
for text in ('{"latched": "offline"}', "{broken", '{"latched": "maybe", "last_sample": 1}', '{"latched": "offline", "last_sample": "now"}'):
    assert run(text) is None, text
state.unlink()
check(run(None) is None, "a missing or broken state file is no outage")
run("offline")
run("offline", seen=3600)
check(run("offline", seen=3600, back=1000)[0] == "warning" and run("offline")[1] == "Attic server is being watched again" and run("online")[1] == "Attic server is back online", "an outage is still remembered when the monitor stops in between")
check(oct(memory.stat().st_mode)[-3:] == "600" and oct(memory.parent.stat().st_mode)[-3:] == "700", "only this account can read what it remembers")
print(f"WATCH_TEST_PASSED {checks} checks")
subprocess.run(["rm", "-r", str(work)], check=True)
