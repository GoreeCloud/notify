# Changelog

## Development foundation — 2026-12-13
Initial selected Notifo topic and policy source; original bounded routing, pure delivery-policy adapter and offline CLI; executable regression fixture. No network delivery or production deployment.

Local qualification: exact upstream manifest 8/8; 52 executable assertions; three CLI exit outcomes; SDK 10.0.405 isolated offline. Hosted verification separately required.

## Development increment — durable events
Original PostgreSQL schema and internal functions: atomic event/outbox creation, scoped idempotency and commit-ordered replay, fenced leases and bounded retries. Local PostgreSQL 16.16 fixture passed concurrency, role denial and abrupt database termination/recovery. No actual provider or service deployment.

## Development increment — scoped database access
Separate publisher, recipient and worker capabilities with session-derived identity, explicit grants and publication consent, revocation serialization, and worker-owned lease completion. Restricted-role negative tests and concurrent revocation fixture extend the original PostgreSQL tests. Original Notifo manifest unchanged. No live role changes, real authentication or delivery.

## Development increment — .NET PostgreSQL adapter
Original parameterized Npgsql adapter for scoped publication, replay and worker operations; sanitized error categories, input bounds, cancellation and pooled-session revocation. Exact package locks and dedicated verification job. Local integration fixture passed 39 checks and warning-free compilation. No public API, real Identity or production delivery.

## Development correction — payload and lease invariants
Three baseline defects reproduced in disposable fixture: ambiguous duplicate JSON properties admitted, excessive nesting admitted, stale worker metadata after exhausted lease reaping. Fixed application validation/replay, database depth and actor invariants, migration refusal/rollback and terminal cleanup. Adapter fixture now passes 52 checks; prior persistence, security, concurrency and crash recovery suite plus legacy upgrade tests passed locally. No dependency change or production mutation.

## Development increment — verified storage connection admission
SecureConnection factory requires explicit configuration and verified TLS/SCRAM with channel binding; admits only the configured restricted capability login, with bounded pooling and sanitized errors. 23 isolated TLS checks and 52 existing adapter checks passed locally; dependency versions and Notifo import unchanged. No actual Identity integration, HTTP service, deployment or release.

## Development candidate — versioned REST API
Original ASP.NET Core endpoint module for authorized publication and paginated replay; mandatory host policy, trusted stream mapping, bounded strict JSON, idempotency and safe errors. 31 isolated HTTP checks passed locally in addition to 52 adapter and 23 TLS checks. No production host or authentication configured.

### REST candidate — issuer/subject resolver
Explicit immutable issuer and subject authorization snapshot, admitted capability handles, rejection of shared login names and ambiguous claims. 27 resolver + 34 HTTP + 52 adapter + 23 TLS checks passed locally. No real Identity token validation, host or deployment.

## Development candidate — consent-gated delivery
Private explicit delivery consent, consent-aware fenced claim and current consent/lease recheck before payload release. Full PostgreSQL regression and real locking races passed; 16 new TLS delivery adapter checks alongside 52 adapter and 23 TLS checks. No provider I/O or live migration.

Breaking correction in the same candidate: migration 005 and the adapter remove the older claim that ignored consent. Reproduced first: five old claims left an unconsented event permanently dead. Callers must use ClaimDeliveryAsync. No outbox rows change.

## Development increment — recipient consent management
Recipients with explicit permission can list named publishers and grant or revoke delivery per publisher and topic. Grants are never retroactive, and every change is recorded. Replay results now name the publisher, so NotificationEvent has two new fields and the adapter needs migration 006. Also fixed: an invalid text escape in a JSON topic returned 500 instead of 400.

## Development candidate — delivery to connected devices
Notify.Delivery library and migration 007: deliver consented events to the recipient's own connected devices, with device confirmation, a bounded retry schedule and no attempt spent while a device is offline. 37 isolated checks against PostgreSQL plus a SQL fixture. No package change, network endpoint, host, phone app or deployment.

## Development increment — held-event expiry
Workers can retire old events that consent does not cover, so they no longer slow every claim. Measured at 100,000 held events, an idle claim fell from about 287 ms to 5 ms. Inbox events are kept, and consented events are never expired. Also fixed: an event whose consent was revoked during a lease could stay leased forever.

## Development increment — device endpoints
Recipients can register, list and remove devices, receive alerts over an authenticated event stream and confirm them. Adds migration 010. PreparedDelivery and OutgoingDelivery now carry the sequence and publisher, so the adapter needs 010. No package change, host, phone app or deployment.

## Development increment — recipient deletion
Recipients with explicit permission can permanently delete their own notifications. Pending delivery stops, and a later publisher retry does not bring them back. Only a content-free deletion record remains.

## Development increment — retention cleanup
An explicitly permitted worker can remove finished delivery records, old consent history and deletion records after fixed periods, with a count-only mode. Inbox notifications are never removed and nothing runs automatically. Delivery records now store when they finished.

## Development increment — access-token check and permissions
Notify can now check GoreeCloud Identity access tokens, asks Identity about each one, and requires the approved permission and kind of caller for every operation. Identity being down refuses the call. No issuer, host, credential or deployment.

## Development increment — Android app
Native app that receives alerts over its own connection, with inbox, sources, devices and settings. Tested on emulators against the real server, worker and database. A release build cannot sign in until Identity supports apps. No publication or physical phone test.

## Development increment — sign-in for the Android app
The app signs in through GoreeCloud Identity in the phone's browser, renews its access by itself and ends it on sign-out. The server tells apps where to sign in. Replaces the pasted test token. Tested on emulators against a throwaway Identity engine. The app's registration at Identity is not approved yet.

## Development increment — limits and access changes
Notify limits how often and how many at once each caller may call, also before it asks Identity, and answers 429 with a waiting time. Access can be added, removed or given a new credential without a restart: running calls finish and a removed person's alert stream ends at once. No new packages and no database change.

## Development increment — server program
One program with the endpoints, sign-in check, limits, delivery and optional housekeeping. It reads one strict settings file, keeps secrets in separate files, speaks only HTTPS, waits for Identity and the database, and changes grants, passwords and the certificate without a restart. Tested as a container with a real database and a throwaway Identity engine. No published image, issuer or deployment.

## Development increment — backup and restore
A tested way to copy the running database and restore it. An export with pg_dump cannot be used, because access records would refuse every login. A small step after a restore keeps phones from missing new alerts. No schedule and no deployment.

## Development increment — private trial package
One program that installs, tests, watches and removes a seven-day trial with made-up accounts, including encrypted nightly copies that are restored and tested at once. Rehearsed on a disposable machine only. Not installed anywhere.

## Development increment — the private trial pauses when memory is low
On Home Server, builds from other work pushed free memory below the limit, and the trial stopped for good after 21 minutes. It now gives its memory back, and resumes by itself. Leaks still stop it for good.

## Development increment — a sender for servers and scripts
One Python file that stores an alert first and then sends it with a service account. Outages, lost answers and sudden ends lose nothing and create no duplicates. Service files report failed services. Not installed anywhere.

## Development increment — a skipped copy no longer passes the trial's check
On Home Server the check said PASS although too little memory was free and no copy was made. It now fails in that case. The report counts at most one good copy for each day.

## Development increment — quiet hours
A person can set one daily period in which alerts wait, and choose sources that may deliver anyway. Migration 012. Waiting costs no attempt, local time and clock changes are followed, and turning it off deletes the times. No app screen yet, nothing deployed.

## Development increment — sign-in address and quiet hours for the Android app
The server program tells the app where people sign in (`publicAddress`). The app sets quiet hours and chooses the sources that may still come through. The app has its new official icon, an alert that pops out of a phone, with a simpler version for the status bar. The sign-in tests now leave the browser the way a person does, and the release check finds the network settings under their shortened name. No publication, no approved registration, no physical phone test.

## Installation for one server — 2026-12-23
`deploy/` installs Notify next to GoreeCloud Identity: two locked containers without a published port, its own certificate authority, registration at Identity, commands for people and senders, backup, restore and removal. Notify proves who it is at Identity with its own P-256 key; a shared secret still works for an Identity without one. The rehearsal runs on a disposable machine with the real Identity installation, web server and sender, and covers the way of an alert from a server to a signed-in app, a repaired registration, a database crash, a restore into a new installation and removed access. Not a release.

## Development increment — the sender copes with a full disk and tidies up
On a full disk the sender crashed and could not report it. It now tries once to send such an alert without storing it. One incomplete file no longer holds back every other alert, and broken characters from a pipe are replaced. Refused and damaged alerts are removed after 30 days. Not installed anywhere.

## Clearer and louder alerts — 2026-12-24
An alert about a failed service now names it in plain words and says why, instead of showing a technical name. In the Android app, critical alerts have a category of their own, slide over the screen and vibrate longer. A small watcher tells people when a server goes offline and when it is back. Correction the same day: the watcher no longer names a clock time, because it used the time zone of the server.

## The inbox as a timeline — 2026-12-24
The Android inbox shows each day as a line with the time on the left. Critical alerts and warnings stand out with their own color and icon, and read ones turn pale. The status line counts what is unread. An empty inbox, an ended sign-in and an open alert have finished screens of their own. With very large text the time moves next to the source. Built from drawings that the founder approved.

## Home screen widgets — 2026-12-24
Three widgets for Android: Latest alerts, At a glance and Quiet hours with a switch, following the approved drawings. They show no alert text until the person allows it for that widget. An opened alert now shows when something happened in the phone's own time. The release check requires one to five widgets, and a test draws every widget in every state and looks for text that is cut off. Not released.

## Widgets fit real home screens — 2026-12-24
On a phone with five columns a new widget is four columns wide and a little lower than drawn. Latest alerts then showed one alert and left half its room empty. It now moves alerts together before it leaves one out, and a single alert may use two lines. At a glance and Quiet hours have a look of their own for that width.

## New settings, with AI and screenshots — 2026-12-25
The Android settings show at the top whether alerts get from the server to the phone, and have clear rows below, following the approved drawings. The AI section lets a person connect their own GoreeCloud AI server or an OpenRouter key. Notify itself has no AI feature and sends nothing to one. A new setting decides about screenshots, screen recording and screen sharing; entering a key is protected from the start. Signing out deletes the key. The shared interface parts are updated to GoreeCloud UI `06e865c`, which also changes the bar at the bottom. Not released.

## A setup guide and tips — 2026-12-25
The Android app starts with a guide in four steps: connect and sign in, allow alerts, choose sources, and quiet hours. It continues where the person left it, says at the end what is really set up, and can be opened again from the settings without changing anything by itself. Three tips light up the real control they are about and end when it is used. Phones that are already signed in keep going without the guide. Built from drawings that the founder approved. Not released.

## A test alert, and updates for the server — 2026-12-25
A signed-in person can send one harmless alert to their own devices, to see that alerts arrive. The words are fixed in the database, it takes the ordinary way, comes during quiet hours too, and is limited to one in ten seconds and twelve an hour. Migration 013. The server package gets `update`: it makes a backup, builds the new version, applies the missing database changes and returns to the version before if the new one does not start. A backup now names its database changes, so a newer installation can take over an older one. The app has no button for the test yet. No server was changed.

## An alert that rings counts as unread — 2026-12-26
On its first connection after signing in, the app takes everything on the server for old and shows it as read. An alert that was delivered at that moment rang, but counted as read too, so the inbox did not mark it and "At a glance" said "All quiet". Now an alert that is delivered for the first time is unread, unless the person has already read it. Found by a test that failed now and then: its pictures show the alert without the bold title of an unread one.

An earlier explanation, an outdated picture that replaces a newer one, was wrong. Its change stays as a precaution: reading the alerts and drawing a widget are now one step.

## Help in the app — 2026-12-26
Settings has a page Help, following the approved drawings. "Check this phone" shows what an alert has to pass and what holds it back, offers the repair next to it, and can send a real test alert. Help also leads to a new [guide](docs/GUIDE.md) and to the private form for security flaws, and shows the version, which now includes the build number. "Report a problem" is left out until GoreeCloud Support can receive reports. Version code 10. Not released.
