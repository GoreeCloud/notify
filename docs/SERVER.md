# The Notify server

`src/Notify.Server` puts the finished parts together in one program: [endpoints](API.md), [sign-in check](SIGN-IN.md), [limits](OPERATIONS.md), [delivery to devices](CONNECTED-DELIVERY.md) and optional housekeeping. It has no rules of its own about who may do what.

**Status: development.** It is tested with a throwaway Identity engine and a disposable database. Nothing is released or deployed, no image is published, and there is no approved issuer.

## Commands

| Command | What it does |
| --- | --- |
| `check FILE` | Tries the settings, files, database logins and Identity. Changes nothing. |
| `run FILE` | Starts Notify. |
| `health FILE` | Succeeds if the running server is ready. The container health check uses it. |

## Settings

One JSON file. Unknown and repeated settings are refused. Nothing is read from environment variables, and no address is built in.

```json
{
  "publicAddress": "https://notify.example.invalid",
  "listen": { "address": "0.0.0.0", "port": 8443, "certificate": "/etc/notify/tls.crt", "key": "/etc/notify/tls.key" },
  "identity": {
    "issuer": "https://identity.example.invalid/realms/family",
    "keyFile": "/etc/notify/identity.key",
    "callers": { "notify-app": "person", "front-door": "service" }
  },
  "database": {
    "host": "db.example.invalid", "port": 5432, "name": "notify",
    "rootCertificate": "/etc/notify/ca.crt", "passwordDirectory": "/etc/notify/passwords"
  },
  "tenant": "00000000-0000-0000-0000-000000000001",
  "workerLogin": "notify_delivery",
  "grants": [
    { "subject": "identity-subject-of-the-service", "permission": "notify.events.publish", "recipient": "00000000-0000-0000-0000-000000000002", "login": "front_door" },
    { "subject": "identity-subject-of-the-person", "permission": "notify.inbox.read", "recipient": "00000000-0000-0000-0000-000000000002", "login": "alex_read" }
  ],
  "maintenance": { "login": "notify_housekeeping", "everyHours": 24, "expireHeldAfterDays": 30, "removeDueRecords": false }
}
```

- `publicAddress` is the address that people type into the app. With it, the server tells apps where people sign in ([SIGN-IN.md](SIGN-IN.md)). Without it, the Android app cannot sign in.
- **Secrets stay out of this file.** `keyFile` is Notify's own key at Identity: one P-256 key as Identity's `client-key` command makes it, readable only by the server's account. Identity knows only its public half. An Identity that has no key for `notify-api` needs `secretFile` with the shared secret instead. Name one of the two. `passwordDirectory` holds one file for each database login, named after the login. Let only the server read them.
- `rootCertificate` under `identity` is optional. When set, only that authority is trusted for Identity.
- Each grant, the worker and housekeeping need their own database login. [ACCESS.md](ACCESS.md) describes the database side, which has the last word.
- The server only speaks HTTPS, with TLS 1.2 or 1.3.

## Changing things while it runs

Edit the files, then send `SIGHUP` (`docker kill --signal HUP NAME`). Grants, database passwords and the certificate change without a restart. Everyone who did not change notices nothing. To remove access, revoke it in the database first.

If anything is wrong with the new files, the log says what, and nothing changes. All other settings need a restart. So does a new key or secret for Identity.

## Starting, stopping and problems

| Situation | What happens |
| --- | --- |
| Identity or the database is not up yet | The server waits and tries every five seconds. It offers nothing until both answer. |
| A setting, file or login is wrong | It stops with a message that names the problem. |
| Identity goes down later | Calls get 503 until it is back. |
| The database goes down later | `/health/ready` answers 503. Work continues when it is back. |
| The database refuses the delivery worker | Alerts wait, `/health/ready` answers 503, and the worker is tried every 15 seconds. The inbox still works. |
| `SIGTERM` | Open streams end, running calls finish, and it stops within about eight seconds. Phones reconnect later. |

After a database restart, a first call can get 503 while old connections are replaced. Trying again works.

`/health/live` and `/health/ready` are open to anyone who can reach the server and answer with one word.

The log goes to standard output. It holds no token, secret, alert content, web address or person. Give it a size limit, because every refused sign-in adds a line.

## Housekeeping

Off unless `maintenance` is set. It runs at the start and then every `everyHours`.

- `expireHeldAfterDays` stops waiting to deliver old alerts that nobody allowed. They stay in the inbox.
- It then counts the records past their [retention period](RETENTION.md) and logs the counts. **It removes them only with `removeDueRecords: true`.** Before the first time, check the counts and verify that a backup restores.
- Its login needs `purge` on its worker grant.

## Container

[deploy/](../deploy/README.md) installs all of this on one server. By hand:

```
docker build -f src/Notify.Server/Containerfile -t LOCAL_NAME .
docker run --read-only --cap-drop ALL --security-opt no-new-privileges -v /path/to/settings:/etc/notify:ro LOCAL_NAME
```

Both base images are pinned by digest. The image has no shell or package manager and runs as user 1654, who must be able to read the settings. Licence texts are in `/app/licenses`.

## Still needed before real use

- The founder's approval of the deployment and of the app's registration at Identity.
- Scheduled copies in an encrypted place. [BACKUP.md](BACKUP.md) has the tested method.
- Load tests on the real computer, monitoring of `/health/ready`, and a decision on GoreeCloud Containers as the engine.

## Tests

`python3 tests/server/run.py` builds the image and runs it with a real database and the Identity engine version that GoreeCloud Identity is built from. It covers the settings above, late start, a whole alert from service to device, reload, a revoked worker, outages, sign-out, stop and restart, and what the log holds.
