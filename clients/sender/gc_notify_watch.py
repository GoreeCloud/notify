#!/usr/bin/env python3
"""Tell people when another computer goes offline, and when it is back.

It does not look by itself. It reads the state file of a monitor that already does, such as
{"latched": "offline", "last_sample": 1798117145}, and calls gc-notify only when something changed.
Run it every minute. It also says so, once, when the monitor itself has stopped working.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import time

STALE = 15 * 60
SENT = (0, 75)  # 75: stored by gc-notify, which sends it later.


def look(path, now):
    """online, offline or unknown. Never guesses from an old or broken file."""
    try:
        state = json.loads(Path(path).read_text(encoding="utf-8"))
        found, seen = state["latched"], state["last_sample"]
        if found in ("online", "offline") and type(seen) is int and -60 <= now - seen <= STALE:
            return found
    except (OSError, ValueError, KeyError, TypeError):
        pass
    return "unknown"


def step(memory, found, now, name):
    """What to remember and what to say. An outage counts from when it was first seen here.
    No clock time in the words: this computer may keep another time than the person. The app shows when."""
    told, since, unknown = memory.get("told", "online"), memory.get("since"), memory.get("unknown_since")
    if found == "unknown":
        if unknown is None:
            return {**memory, "unknown_since": now}, None
        if now - unknown < STALE or memory.get("unknown_told"):
            return memory, None
        return {**memory, "unknown_told": True}, ("warning", f"Can't tell whether {name} is online", "The check that watches it has stopped working. You won't hear about an outage until it's repaired.")
    kept = {"told": told, "since": since}
    if found == "offline" and told != "offline":
        return {"told": "offline", "since": now}, ("critical", f"{name} is offline", "Nothing on it can be reached, and it can't report its own problems. Check its power and network.")
    if found == "online" and told == "offline":
        minutes = max(1, round((now - (since or now)) / 60))
        long = f"{minutes} minutes" if minutes < 120 else f"{round(minutes / 60)} hours"
        return {"told": "online", "since": now}, ("info", f"{name} is back online", f"It was offline for about {long if minutes > 1 else 'a minute'}.")
    if memory.get("unknown_told"):
        return kept, ("info", f"{name} is being watched again", f"It is {found} right now.")
    return kept, None


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--state", required=True, help="the monitor's state file")
    parser.add_argument("--name", required=True, help="what people call that computer")
    parser.add_argument("--topic", default="servers/offline")
    parser.add_argument("--memory", required=True, help="a file of this program's own, in a private folder")
    parser.add_argument("--sender", default=str(Path.home() / ".local/bin/gc-notify"))
    args = parser.parse_args()
    os.umask(0o077)
    path, now = Path(args.memory), int(time.time())
    try:
        memory = json.loads(path.read_text(encoding="utf-8"))
        memory = memory if isinstance(memory, dict) else {}
    except (OSError, ValueError):
        memory = {}
    after, words = step(memory, look(args.state, now), now, args.name)
    if words:
        level, title, body = words
        done = subprocess.run([sys.executable, "-I", "-B", args.sender, "send", "--topic", args.topic, "--level", level, "--title", title, "--body", body], timeout=300)
        if done.returncode not in SENT:
            return done.returncode  # Not remembered, so the next run tries again.
    if after != memory:
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        part = path.with_name(path.name + ".part")
        part.write_text(json.dumps(after), encoding="utf-8")
        part.replace(path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
