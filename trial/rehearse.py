#!/usr/bin/env python3
"""Rehearse the private trial twice on a disposable GitHub-hosted machine."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
MOUNT = Path("/mnt/notify-trial-drive")


def sudo(*args):
    subprocess.run(["sudo", *map(str, args)], check=True, timeout=300, stdout=subprocess.DEVNULL)


def make_drive(name):
    """A small ext4 drive in a file. Returns the file and its UUID."""
    image = Path(os.environ["RUNNER_TEMP"]) / name
    subprocess.run(["truncate", "-s", "3G", image], check=True)
    subprocess.run(["mkfs.ext4", "-q", "-F", image], check=True)
    mount(image)
    sudo("chown", f"{os.getuid()}:{os.getgid()}", MOUNT)
    found = subprocess.run(["findmnt", "-n", "-o", "UUID", MOUNT], check=True, capture_output=True, text=True).stdout.strip()
    sudo("umount", MOUNT)
    return image, found


def mount(image):
    sudo("mount", "-o", "loop,noexec,nosuid,nodev", image, MOUNT)


def main():
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        sys.exit("The rehearsal runs only on a disposable hosted machine")
    sys.path.insert(0, str(HERE))
    import trial
    # Four alerts were due after an hour. Two were tried, and one of those did not arrive.
    results = [{"time": "2026-01-01T00:00:00Z", "seconds": 0.5}, {"time": "2026-01-01T00:15:00Z", "seconds": None}]
    assert trial.score(results, 1767225600 + 3600) == {"days": 0.04, "running_days": 0.02, "paused_hours": 0.0, "pauses": 0, "tries": 2, "missing": 2, "delivered_percent": 25.0}
    # Eight alerts were due after two hours. One ran and then paused, four fell in the pause, one was missed, and two ran.
    results = [{"time": "2026-01-01T00:00:00Z", "seconds": 0.5, "then_paused": True}, *[{"time": "", "paused": True}] * 4, *[{"time": "", "seconds": 1}] * 2]
    assert trial.score(results, 1767225600 + 7200) == {"days": 0.08, "running_days": 0.02, "paused_hours": 1.25, "pauses": 1, "tries": 3, "missing": 1, "delivered_percent": 75.0}
    sudo("mkdir", "-p", MOUNT)
    (right, right_id), (wrong, _) = make_drive("right.img"), make_drive("wrong.img")
    mount(right)
    folder = MOUNT / "Notify Trial Copies"

    def tool(*args, installed=True, refused=None):
        script = trial.HOME / "trial.py" if installed else HERE / "trial.py"
        done = subprocess.run([sys.executable, "-I", "-B", str(script), *args], timeout=1800, text=True, capture_output=refused is not None)
        if refused is None:
            assert done.returncode == 0, args
        else:
            assert done.returncode and refused in done.stderr, (args, done.stdout[-1500:], done.stderr[-1500:])

    options = ["--identity-zip", os.environ["TRIAL_IDENTITY_ZIP"], "--identity-source", os.environ["TRIAL_IDENTITY_SOURCE"], "--kopia", os.environ["TRIAL_KOPIA"],
               "--copies", str(folder), "--copies-drive", right_id, "--small-drive", "--min-memory-gb", "1", "--min-disk-gb", "2"]
    for turn in (1, 2):
        print(f"::group::Trial rehearsal {turn} of 2", flush=True)
        before = trial.surroundings()
        if turn == 1:
            sudo("umount", MOUNT)
            tool("install", *options, installed=False, refused="missing or is another drive")
            mount(right)
            assert not trial.HOME.exists() and trial.surroundings() == before
        tool("install", *options, installed=False)
        now = trial.surroundings()
        assert now["listeners"] == before["listeners"] and now["containers"] == before["containers"], "install started something"
        tool("start")
        people = (trial.STATE / "people.json").read_text()
        tool("check", "--alone", *(["--expiry"] if turn == 1 else []))
        tool("stop")
        assert trial.surroundings()["listeners"] == before["listeners"], "stop left a listener"
        tool("start", "--watch")
        assert (trial.STATE / "people.json").read_text() == people, "a restart made new accounts"
        for _ in range(3):
            tool("probe")

        # Restart Docker and every user service, as a machine restart does. Nobody helps.
        parts_before = {name: trial.main_process(name) for name in (*trial.PARTS, trial.DEVICE)}
        began = time.monotonic()
        sudo("systemctl", "restart", "docker.service", f"user@{os.getuid()}.service")
        assert trial.received(trial.send(), 240) is not None, "alerts did not come back"
        assert all(trial.main_process(name) not in (0, old) for name, old in parts_before.items()), "a part did not restart"
        for timer in (trial.PROBE, trial.COPY):
            assert trial.user_services("is-active", timer).strip() == "active", timer
        print(f"PASS everything came back by itself after the system services restarted ({time.monotonic() - began:.0f}s)", flush=True)
        # The copy also has to work the way that the timer runs it.
        trial.user_services("start", f"{trial.PREFIX}-copy.service", timeout=1800)
        assert trial.lines("copies.jsonl")[-1]["ok"], trial.lines("copies.jsonl")[-1]
        report = subprocess.run([sys.executable, "-I", "-B", str(trial.HOME / "trial.py"), "report"], check=True, capture_output=True, text=True, timeout=600).stdout
        print(report, flush=True)
        assert json.loads(report)["pass_so_far"] and not json.loads(report)["finished"], "the report does not pass"

        # Too little memory: everything of the trial goes off, stays off, and comes back by itself.
        options_now = trial.load("options.json")
        trial.private(trial.STATE / "options.json", json.dumps({**options_now, "memory_gb": 1000, "resume_gb": 1001.5}))
        tool("probe")
        assert trial.paused() and trial.surroundings()["listeners"] == before["listeners"], "the trial did not pause"
        assert not any(trial.main_process(name) for name in (*trial.PARTS, trial.DEVICE)), "a part runs during the pause"
        tool("probe")
        tool("copy")
        assert "paused" in trial.lines("results.jsonl")[-1] and trial.lines("copies.jsonl")[-1]["skipped"] == "paused"
        try:
            trial.copy_now()
        except AssertionError as error:
            assert "no copy was tested" in str(error)
        else:
            raise AssertionError("a skipped copy passed as a tested one")
        sudo("systemctl", "restart", "docker.service")
        assert trial.surroundings()["listeners"] == before["listeners"], "a restart of Docker ended the pause"
        during = json.loads(subprocess.run([sys.executable, "-I", "-B", str(trial.HOME / "trial.py"), "report"], check=True, capture_output=True, text=True, timeout=600).stdout)
        assert during["paused_now"] and during["pauses"] == 1 and during["inbox"] is None and during["copies_skipped"] == 2 and not during["copies_failed"], during
        trial.private(trial.STATE / "options.json", json.dumps(options_now))
        trial.user_services("start", f"{trial.PREFIX}-probe.service", timeout=1800)
        last = trial.lines("results.jsonl")[-1]
        assert not trial.paused() and last.get("resumed") and last["seconds"] is not None and last["outsider"] == 403, last
        assert (trial.STATE / "people.json").read_text() == people and trial.exactly_once()["lost"] == 0, "something was lost in the pause"
        print("PASS with too little memory the trial pauses, and it resumes by itself", flush=True)

        if turn == 1:
            # No drive, or another one: no copy anywhere else, and removal refuses to leave something behind.
            sudo("umount", MOUNT)
            tool("copy", refused="missing or is another drive")
            assert not any(MOUNT.iterdir()), "something was written next to the missing drive"
            tool("remove", refused="connect the drive")
            mount(wrong)
            tool("copy", refused="missing or is another drive")
            tool("remove", refused="connect the drive")
            assert [p.name for p in MOUNT.iterdir()] == ["lost+found"], "something was written on another drive"
            sudo("umount", MOUNT)
            mount(right)
            tool("copy")
            print("PASS without the right drive nothing is copied elsewhere, and copies work again when it is back", flush=True)
        else:
            # Damage the store of copies. The next nightly test has to notice.
            largest = max((p for p in (folder / "store").glob("p*/**/*") if p.is_file()), key=lambda p: p.stat().st_size)
            content = bytearray(largest.read_bytes())
            content[len(content) // 2] ^= 255
            largest.chmod(0o600)
            largest.write_bytes(content)
            tool("copy", refused="damaged")
            print("PASS a damaged store of copies is noticed", flush=True)

            # A changed program must not start.
            program = trial.HOME / "storage/after-restore.sql"
            original = program.read_text()
            program.write_text(original + "\n")
            tool("start", refused="changed since it was installed")
            program.write_text(original)

            # The trial must stop itself. Let the outsider in on purpose, then watch.
            config = trial.load("notify/config.json")
            ids = json.loads(people)
            for grant in config["grants"]:
                if grant["subject"] == ids[trial.NEIGHBOUR]:
                    grant["subject"] = ids[trial.OUTSIDER]
            trial.private(trial.STATE / "notify/config.json", json.dumps(config))
            subprocess.run(["docker", "kill", "--signal", "HUP", trial.container("notify")], check=True, capture_output=True)
            time.sleep(5)
            tool("probe", refused="a refused person got an answer")
            assert trial.surroundings()["listeners"] == before["listeners"], "the trial did not stop"
            tool("start", refused="stopped itself")
            print("PASS the trial stopped itself when a refused person got an answer", flush=True)

        (MOUNT / "someone else's file").write_text("keep")
        began = time.monotonic()
        subprocess.run([sys.executable, "-I", "-B", str(HERE / "trial.py"), "remove"], check=True, timeout=300)
        assert time.monotonic() - began < 300 and trial.surroundings() == before, "something was left behind"
        assert sorted(p.name for p in MOUNT.iterdir()) == ["lost+found", "someone else's file"], "the drive is not as it was"
        print("::endgroup::", flush=True)
        print(f"Private trial rehearsal {turn} of 2: installed, checked, copied, restored, stopped, started again and removed with nothing left behind.", flush=True)


if __name__ == "__main__":
    main()
