# Notify for Android

A native Kotlin and Jetpack Compose app in `clients/android`. It receives alerts from the person's own Notify server, without an outside push service. It uses the [device endpoints](DEVICES.md).

**Status: development.** A release build can't sign in yet. The server can [check Identity tokens](SIGN-IN.md), but no issuer or app client is approved (NOTIFY-004). Development builds accept a pasted test token for a test server. Nothing is published, and it hasn't been tested on a physical phone.

## What it does

- **Setup:** server address, a name for the phone, and sign-in. There is no built-in server. Addresses must use HTTPS.
- **Inbox:** alerts stored on the phone, with source, level and time.
- **Sources:** choose who may send alerts. Everything is off at first.
- **Devices:** see and remove other devices.
- **Settings:** pause, rename, sound settings, sign out.

## How receiving works

A foreground service keeps one connection open. Android shows a quiet permanent notice for it.

1. The app reads what it missed from the server's inbox, without announcing it.
2. It opens the stream. For each alert it stores it, shows a notification, then confirms it.
3. When the connection ends it tries again, waiting 1 second after a normal end and up to 5 minutes after failures.

It reconnects at once when the network changes. Identity tokens last five minutes at most, so the server will end each connection by then. The app renews the sign-in and connects again, which will use more battery than one long connection. That still has to be measured on a phone. A check every 15 minutes replaces a connection that died while the phone slept. The service starts again after the phone restarts or the app is updated.

| Situation | What happens |
| --- | --- |
| The same alert arrives twice | It is announced once |
| Storage is full | The alert isn't confirmed, so the server sends it again |
| Notifications are turned off | Alerts still reach the inbox, which shows how to turn them on |
| Battery limits apply | Alerts may be late. The inbox offers to lift the limit |
| Signed out, removed, or a ninth device | Receiving stops, and a notification says why |

## What publishers should send

The payload can be any JSON object. The app understands these fields:

| Field | Use |
| --- | --- |
| `title` | One short line |
| `body` | The message. `message` also works |
| `level` | `info`, `warning` or `critical`. It changes the icon and color, not the sound |

Other fields are listed under Details when the alert is open. Without a title, the notification shows the source's name.

## Privacy and security

- The token is encrypted with a key from Android's keystore. Android backups leave everything out.
- Alerts are stored unencrypted in the app's private storage, protected by the phone's own encryption and lock.
- A locked phone shows "New alert" when the person hides sensitive content.
- The app never follows redirects, so the token only goes to the configured server.
- Signing out removes the device from the server and erases the phone's copy.
- The phone keeps the newest 5,000 alerts. The server keeps the rest.

**Known gap:** an alert deleted elsewhere stays on this phone until sign-out, because the server has no list of deletions yet.

## Build and test

Needs JDK 21, Gradle 9.4.1 and Android platform 37.1.

    gradle -p clients/android :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
    ANDROID_SERIAL=emulator-5554 bash tests/android/serve.sh 18080 bash tests/android/e2e.sh /tmp/evidence

The second command starts a disposable server with its worker and database, and runs the app against it on an emulator. It covers delivery, deep sleep, losing the network, pausing, removal and a restart. It erases the development app on that emulator.

The UI module in `vendor/gc-ui` is an unchanged copy; `verify.py` checks it. Icons come from Keyline (MIT, `licenses/keyline.txt`), and the bell from GoreeCloud/brand-assets.
