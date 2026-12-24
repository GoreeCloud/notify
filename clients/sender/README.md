# Sender

`gc_notify.py` sends alerts to Notify from a server or a script. It is one file and needs only Python 3.9 or newer on Linux. **It is not installed anywhere yet,** because Notify has no real host so far.

## What it promises

- **An alert is stored first** in a private folder, and leaves it only after Notify accepted it. It survives an outage, a restart and a sudden end of the program.
- **No duplicates.** Every repeat uses the same key and the same text, also when an answer got lost.
- **Critical alerts go first,** then the oldest.
- **Nothing is shown.** Messages and errors never hold alert text, a token or a secret.
- **It trusts nobody by accident.** Only HTTPS with a checked certificate, no redirects, no proxy, and no secret file that others can read.

An alert that waited for 72 hours is dropped, with a message. At most 500 can wait. Refused and damaged alerts are set aside for 30 days, at most 100 of them. All of these are plain text that only this account can read.

**When the disk is full,** an alert cannot be stored. Then the sender tries once to send it at once, because the full disk may be the very thing to report. Only if that fails too is the alert lost, and the sender says so.

## Settings

`~/.config/goreecloud-notify-sender/settings.json`:

```json
{
  "notify": "https://notify.example.invalid",
  "issuer": "https://identity.example.invalid/realms/family",
  "clientId": "attic-server",
  "secretFile": "/home/me/.config/goreecloud-notify-sender/secret",
  "rootCertificate": "/home/me/.config/goreecloud-notify-sender/ca.crt"
}
```

`rootCertificate` is needed only for a private certificate authority. `waitingFolder` moves the private folder from `~/.local/state/goreecloud-notify-sender`. The sender needs its own service account in Identity with `notify.events.publish`, a grant for each topic, and a name that people can recognize. See [SIGN-IN.md](../../docs/SIGN-IN.md) and [CONSENT.md](../../docs/CONSENT.md). People receive its alerts only after they allowed it.

## Use

```sh
gc-notify check
gc-notify send --topic servers/backup --title "Backup failed" --body "The drive is full" --level critical
journalctl -u backup -n 20 | gc-notify send --topic servers/backup --title "Backup failed" --body -
gc-notify send --topic servers/disk --title "Disk almost full" --repeat-after 360
gc-notify send-waiting
gc-notify status
```

| Exit code | Meaning |
| --- | --- |
| 0 | Sent, or skipped because of `--repeat-after` |
| 1 | Not sent, and no further try: Notify refused it for good and it is set aside, or it could be neither stored nor sent |
| 2 | Wrong use or settings. Nothing was stored |
| 75 | Stored, and sent later |

Each alert also says when it happened, because it can arrive late. Text longer than 3,500 characters is shortened. **Logs can hold private data,** so think before you pipe one into an alert.

## When a service fails

The files in `systemd/` are for user services, with the program installed as `~/.local/bin/gc-notify`:

- `goreecloud-notify-failure@.service` tells you that a service failed, at most once an hour for each service. Add `OnFailure=goreecloud-notify-failure@%n.service` to the `[Unit]` part of that service.
  - The alert says what failed and why: "Nightly backup failed. It ended with error 1." The name comes from `jobs` in the settings, or else from the service's own description:

    ```json
    "jobs": {"attic-backup.service": "Nightly backup"}
    ```
  - `gc-notify failed SERVICE` sends the same alert by hand.
- `goreecloud-notify-waiting.timer` sends what is waiting every five minutes.

## When a computer goes offline

A server cannot report that it is off or without a network. Another one has to. `gc_notify_watch.py` runs there every minute, next to a monitor that already checks the first one and writes a state file such as `{"latched": "offline", "last_sample": 1798117145}`.

```sh
gc_notify_watch.py --state MONITOR/state.json --name "Attic server" --memory ~/.local/state/goreecloud-notify-watch/attic.json
```

It sends a critical alert when the computer goes offline, and another one when it is back. If the monitor has been silent for 15 minutes, it says that once too. It never takes an old or broken state file for an outage. The sender needs the topic `servers/offline`, or name another one with `--topic`.

## Limits

- If the computer that runs Notify is off, nobody gets an alert. The app then shows "Waiting for your server".
- After a refusal for a missing permission it keeps trying until the alert is 72 hours old.

## Verification

`python3 tests/sender/run.py` runs 71 checks against made-up servers, with lost answers, outages, a full disk, sudden ends, eight senders at once, failed services and wrong settings. `python3 tests/sender/watch.py` runs 15 checks on the watcher. `tests/server/run.py` runs the sender against the real Notify server and a real Identity engine, also while Notify is stopped.
