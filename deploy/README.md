# Install Notify on a server

For one family on one Linux server that already runs [GoreeCloud Identity](https://github.com/GoreeCloud/identity) and a Caddy web server. It needs Docker with Compose, Python 3.11 or newer and OpenSSL, and no administrator rights.

```
python3 deploy/notify.py install --host notify.example.org --issuer https://identity.example.org/realms/family \
  --identity-network goreecloud-identity-services
cd ~/.local/share/goreecloud/notify
python3 notify.py register            # Identity restarts. Nobody can sign in for about a minute
python3 notify.py add-person alex     # an existing account at Identity
python3 notify.py start
python3 notify.py check
```

**Nobody can reach Notify yet.** To open it, connect the web server's container to the network `goreecloud-notify-ingress` and add `notify.caddy` to its Caddyfile. Test the Caddyfile before you load it. Taking both away again closes Notify.

## What it sets up

- Two locked containers: Notify and its own PostgreSQL. Neither publishes a port. The web server reaches only Notify, and only its interface for apps.
- One private folder, `~/.local/share/goreecloud/notify`, with the settings, the database and every secret.
- A certificate authority for this installation. Its key is deleted at once, so nobody can make another certificate with it. The certificates last ten years.
- Notify's own key for Identity. Identity learns only the public half.

## What it changes at Identity

`register` uses Identity's own recovery command on the same server. That needs no stored administrator password, and restarts Identity once. It creates `notify-api`, five permissions, the app `notify-android` and one service account for each sender. It also stops the engine from writing a sender's network address into its sign-in. Repeating it repairs what differs and signs nobody out.

Two things about the app go beyond what Identity's own generator offers, so they need the owner's approval:

- Its return address is `com.goreecloud.notify:/signed-in`. Another app on the same phone could claim it too. PKCE makes a stolen answer useless.
- It may ask to stay signed in (`offline_access`). Without that, a phone stops receiving alerts when the sign-in ends.

## Senders

```
python3 notify.py add-sender attic-server --title "Attic server" --topic servers/backup --to alex
```

It prints where the secret is. Put it on the other server with the [sender](../clients/sender/README.md). One sender writes to one person. The alerts reach the phone only after that person turned them on in the app.

`remove-sender` and `remove-person` take effect at once. An ID that was used is never given to another sender.

## Reaching Identity

Notify asks Identity about every call. `goreecloud-identity-services` is Identity's own network for services on the same server. The web server must have joined it under Identity's name, as Identity's guide says. Notify then has a high limit of its own, and its containers cannot reach the internet at all.

Without `--identity-network`, Notify uses Identity's public address and shares the low limit of an ordinary visitor. Use that only when Identity runs elsewhere. `register` and `add-person` need Identity on the same server.

## Update

Get the new source into a folder of its own, look at what changed, then run from there:

```
python3 deploy/notify.py update
```

It makes a backup, builds the new version, applies the database changes that are missing and restarts Notify. Phones reconnect by themselves. If the new version is not healthy within three minutes, the version before it returns. Database changes stay, because each one leaves the version before it working.

It refuses source that is older than the installation, and an installation that is not healthy. The web server's part, `notify.caddy`, is not changed. The version before stays on the server as the image `goreecloud-notify:previous` until the next update.

## Backup

`backup` copies the whole database while Notify runs and keeps 14 copies in `~/.local/share/goreecloud/notify-backups`. **A copy holds alerts and every secret.** Move it to another computer only encrypted. Nothing makes copies on a schedule yet.

To restore, remove the old installation, install again with the same host name, then run `restore FOLDER`, `register` and `start`. Every file is checked first. A backup from an older version gets the missing database changes, and one from a newer version is refused. [BACKUP.md](../docs/BACKUP.md) says what an older copy undoes.

## Verification

`rehearse.py` runs on a disposable GitHub machine with the real Identity installation, web server and sender. A made-up person signs in through the app's registration and receives an alert. Then it repairs a changed registration, ends the database by force, restores a backup into a newer installation, updates it, tries an update that does not start, takes access away and removes everything. It does not cover a public certificate, a real phone, a restart of the whole server, or an installation without `--identity-network`.
