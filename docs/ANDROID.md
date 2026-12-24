# Notify for Android

A native Kotlin and Jetpack Compose app in `clients/android`. It receives alerts from the person's own Notify server, without an outside push service. It uses the [device endpoints](DEVICES.md).

**Status: development.** The app signs in through GoreeCloud Identity, tested against a throwaway Identity engine. Real use needs an approved Identity, this app's registration there, and a Notify host (NOTIFY-004) whose settings have [`publicAddress`](SERVER.md#settings). Nothing is published, and it hasn't been tested on a physical phone.

## What it does

- **Setup:** server address, a name for the phone, and sign-in. There is no built-in server. Addresses must use HTTPS.
- **Inbox:** alerts stored on the phone, with source, level and time.
- **Sources:** choose who may send alerts. Everything is off at first.
- **Devices:** see and remove other devices.
- **Settings:** pause, [quiet hours](QUIET-HOURS.md), rename, sound settings, sign out. While quiet hours are on, Sources offers which ones may still come through.

## Signing in

1. The person types the server's address and taps **Sign In with Identity**.
2. The app asks that server where people sign in ([RFC 9728](https://www.rfc-editor.org/rfc/rfc9728)), then reads that issuer's own metadata.
3. The phone's browser opens Identity's page. The app never sees the password.
4. The browser returns to the app, which exchanges the answer, checks the signed proof of who signed in, and checks that this person may use the server. Nothing is kept before that.

It uses OpenID Connect with an authorization code and PKCE, following [RFC 8252](https://www.rfc-editor.org/rfc/rfc8252). Nimbus OAuth/OIDC 11.39.1 (Apache-2.0) does the protocol and signature work. AppAuth was not chosen because its last release is from December 2021.

| Situation | What happens |
| --- | --- |
| An access token is about to end | The app renews it by itself, one renewal at a time |
| Identity can't be reached | The app waits and tries again. Nobody is signed out |
| Identity ended the sign-in | Receiving stops with a notification. Signing in again as the same person keeps the phone and its alerts |
| Someone else signs in | The previous person's alerts are erased first |
| Sign out | The app removes the device, ends its sign-in at Identity and erases its data. The next sign-in asks who it is |
| The browser is closed halfway | Cancel, then try again. An attempt ends after ten minutes |

### Registration at Identity

An administrator registers the app once per Identity Space. **This record still needs the founder's approval.** `tests/android/identity.py` holds the tested version. It follows Identity's generator, with two additions:

| Setting | Value |
| --- | --- |
| Client ID | `notify-android`, public, PKCE S256 required |
| Callback | `com.goreecloud.notify:/signed-in`. The generator accepts only web and loopback addresses, and neither fits a phone app that works with anyone's server |
| Optional permissions | `notify.inbox.read`, `notify.consents.manage`, `notify.devices.use`, and `offline_access` |

`offline_access` keeps the phone signed in between uses. Without it, a phone that is off for half an hour, or simply the next day, would be signed out and miss alerts. It also needs Identity's role of the same name, which people normally get by default. Without that role, Identity refuses the sign-in. The person or an administrator can end it at Identity at any time.

**Known risk:** Identity's tests accept each refresh token once. If the answer to a renewal gets lost on a bad connection, the app no longer has a valid one and the person must sign in again. With a renewal every few minutes this will happen now and then. Identity can allow one repeat (`refreshTokenMaxReuse` 1), which needs its own decision.

## How receiving works

A foreground service keeps one connection open. Android shows a quiet permanent notice for it.

1. The app reads what it missed from the server's inbox, without announcing it.
2. It opens the stream. For each alert it stores it, shows a notification, then confirms it.
3. When the connection ends it tries again, waiting 1 second after a normal end and up to 5 minutes after failures.

It reconnects at once when the network changes. Identity tokens last five minutes at most, and the server ends each connection by then. The app renews the token and connects again, which uses more battery than one long connection. That still has to be measured on a phone. A check every 15 minutes replaces a connection that died while the phone slept. The service starts again after the phone restarts or the app is updated.

| Situation | What happens |
| --- | --- |
| The same alert arrives twice | It is announced once |
| Storage is full | The alert isn't confirmed, so the server sends it again |
| Notifications are turned off | Alerts still reach the inbox, which shows how to turn them on |
| Battery limits apply | Alerts may be late. The inbox offers to lift the limit |
| Sign-in ended, removed, or a ninth device | Receiving stops, and a notification says why |

## What publishers should send

The payload can be any JSON object. The app understands these fields:

| Field | Use |
| --- | --- |
| `title` | One short line |
| `body` | The message. `message` also works |
| `level` | `info`, `warning` or `critical`. It changes the icon and color. A `critical` alert also slides over the screen and vibrates longer, in a category of its own that people can change or silence |

Other fields are listed under Details when the alert is open. Without a title, the notification shows the source's name.

## Privacy and security

- The tokens are encrypted with a key from Android's keystore. Android backups leave everything out.
- Alerts are stored unencrypted in the app's private storage, protected by the phone's own encryption and lock.
- A locked phone shows "New alert" when the person hides sensitive content.
- The app never follows redirects, so tokens only go to the configured server and its issuer. Every Identity address must belong to that one issuer.
- A dishonest server could name the real Identity and then misuse the token it receives until it expires. Only connect to a server you trust.
- Quiet hours are kept by the server and count for all of the person's devices. The phone stores none of it.
- The phone keeps the newest 5,000 alerts. The server keeps the rest.

**Known gap:** an alert deleted elsewhere stays on this phone until sign-out, because the server has no list of deletions yet.

## Build and test

Needs JDK 21, Gradle 9.4.1 and Android platform 37.1.

    gradle -p clients/android :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
    ANDROID_SERIAL=emulator-5554 bash tests/android/serve.sh 18080 18443 bash tests/android/e2e.sh /tmp/evidence

The second command starts a disposable server with its worker, its database and a real Identity engine (upstream Keycloak 26.8.4), and runs the app against them on an emulator with Chrome. It covers signing in with the browser, renewal, a sign-in that ends at Identity, delivery, deep sleep, losing the network, pausing, quiet hours, removal and a restart. It erases the development app on that emulator and makes it trust a throwaway certificate. `tests/android/release-start.sh` opens the release build once.

The UI module in `vendor/gc-ui` is an unchanged copy; `verify.py` checks it. Icons come from Keyline (MIT, `licenses/keyline.txt`), and the app icon from [GoreeCloud/brand-assets](https://github.com/GoreeCloud/brand-assets/tree/main/products/notify). `brand.sha256` pins its files.
