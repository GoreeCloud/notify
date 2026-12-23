# Private trial: Notify with made-up accounts

This package installs, tests and removes a private trial of the [Notify server](../docs/SERVER.md) on one Linux computer. It uses made-up accounts and runs for seven days. The founder approved the plan on December 22, 2026, including an exception to use Identity for this trial only. Installing it on a real computer needs a separate approval. **It is not a release, and it must not be used with real accounts.**

| Part | How it runs |
| --- | --- |
| Notify | Container on `127.0.0.1:18855`, read-only |
| PostgreSQL 16 for Notify | Container on a private network, no port |
| Identity, in production mode | Container on `127.0.0.1:18853`, read-only |
| MariaDB for Identity | Container on a private network, no port |
| Test device | User service that keeps a connection open and confirms alerts |
| Alert every 15 minutes, copy every night at 6:00 | User timers |

No container can reach the internet. Never push the images or share the built Identity server. Its [rights review](https://github.com/GoreeCloud/identity/blob/main/docs/DISTRIBUTION-RIGHTS.md) is still open.

## Use

`trial.py` needs only Python, Docker Compose, OpenSSL, Kopia 0.23.1 and user services that keep running after logout (`loginctl enable-linger`).

| Command | What it does |
| --- | --- |
| `install` | Builds both images, makes the passwords and certificates, and makes the store for copies. Starts nothing |
| `start` | Starts everything. The first time, it also creates the made-up accounts. `--watch` adds the alerts and the nightly copy |
| `check` | Runs every pass-or-fail test in the plan, including outages, crashes, and a copy with a restore. `--expiry` adds the wait for an open connection to end after a sign-out. `--alone` also fails on any change by other programs, for a computer that does nothing else |
| `copy` | Copies the running database, then starts a second Notify on the copy and compares its inbox |
| `report` | Shows success rates, counting missed alerts as failures, checks that every alert is in the inbox once, and searches the logs for names, secrets and alert text |
| `stop` | Stops everything and keeps the files |
| `remove` | Deletes the containers, images, services, passwords, files and copies |

`install` needs Identity's server ZIP, a checkout of the same Identity revision, the Kopia program, and a new folder on the backup drive with that drive's UUID. `.github/workflows/trial.yml` names the exact revision and shows how to build the ZIP.

**It stops by itself, for good,** if a stranger gets an answer, an alert that was not allowed reaches the device, or free disk space falls below the plan's limit.

**It pauses by itself** if less than 1.5 GB of memory is free. All its containers and the test device go off. Every 15 minutes it looks again, and it resumes when 3 GB is free. A copy that falls in a pause, or that finds less than 3 GB free, is skipped.

**It is finished** after seven full days of running and seven good copies, within 14 days. Paused time counts neither as running nor as missed, and the report shows it. If the whole computer is off, the alerts of that time count as missed.

## Copies

- The copy streams from the database into Kopia's encrypted store on the named drive. **Nothing is written to the computer's own disk**, not even a cache.
- If the drive is missing or is another one, the copy fails. It never uses another place.
- Every copy is tested at once: read back from the drive, unpacked into memory, compared with its checksums, and used by a second Notify. A device that was ahead must still receive new alerts.
- The store's password is in the trial's private folder. Real use needs a second place for it.
- `remove` deletes only the trial's own folder on the drive, and only if the trial's mark is in it.

## Rehearse

`rehearse.py` does a complete round twice on a disposable machine and checks that nothing is left behind. It refuses to run anywhere except a hosted GitHub runner. It also takes the drive away, connects a wrong one, damages the store, and lets a stranger in on purpose. It restarts Docker and all user services, but it cannot restart the whole machine.

## Limits

- Everything runs under one Linux account, so that account can read all passwords.
- Docker's build cache can keep layers of both images after `remove`.
- A copy needs up to about 1 GB of extra memory for a minute.
