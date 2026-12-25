# Backup and restore

What a copy of Notify's database must contain, and what to do after restoring one. Tested with disposable data. Nothing makes copies on a schedule yet.

## Making a copy

**Copy the whole PostgreSQL server, not an export.** Access records refer to each database login by the server's internal number. `pg_dump` and `pg_dumpall` create new numbers, so after an import every login is refused and nothing explains why. Use a physical copy, such as `pg_basebackup` or pgBackRest.

```
pg_basebackup -D COPY -c fast -X stream
pg_verifybackup COPY
```

- Notify keeps running meanwhile.
- `pg_verifybackup` compares every file with its checksum. It does not replace a test restore.
- The copy holds alerts, consent and password hashes. Encrypt it before it leaves the computer, and keep it on another drive.
- Also keep the settings file. The secrets, certificate and database passwords belong in a password manager, not next to the copy.

## Restoring

1. Stop Notify. Keep the damaged database until the end.
2. Put the copy in an empty data folder of the same PostgreSQL major version and start it.
3. Run `storage/postgres/after-restore.sql` as the administrator. **Do not skip this.** Phones remember the last alert number they read. Without this step they silently miss new alerts until the old number is reached again.
4. If the copy is from an older version of Notify, apply the newer files in `storage/postgres/` in order.
5. Point Notify's settings at the restored server, run `check`, then start it.

## What an older copy undoes

Everything after the copy is gone, and nobody is told:

| Change made after the copy | After the restore |
| --- | --- |
| New alerts | Lost from the inbox. Phones that already received them keep them |
| Deleted alerts | Back in the inbox |
| A source turned off | On again |
| A device removed | Registered again. It still needs a sign-in, so end that in Identity |
| Access removed in the database | Granted again. Notify's settings file still decides who gets in, so use the current file, not one from the time of the copy |

Tell the people who use it what the time of the copy was. A continuous archive, as pgBackRest makes, shortens the gap from a day to minutes.

## Tests

`python3 tests/server/run.py` copies the running database, notices a damaged copy, restores the good one as a new server and starts Notify on it. It then checks that all logins work, the inbox matches the copy, and a phone that was ahead still receives new alerts.
