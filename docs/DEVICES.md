# Devices: registration, stream and confirmation

The endpoints a recipient's own device uses to receive alerts, built on [delivery to connected devices](CONNECTED-DELIVERY.md). This is an endpoint module with migration 010. There is no host, real sign-in or deployment yet. The [Android app](ANDROID.md) uses these endpoints.

## Endpoints

`MapNotifyDevicesV1` adds these routes. They need the same verified access token policy as the rest of the API and the separate `UseDevices` operation.

| Method | Route | Purpose |
| --- | --- | --- |
| GET | `/v1/devices` | List registered devices, when each was last seen, and whether it is connected to this server |
| PUT | `/v1/devices/{id}` | Register or rename. Body: exactly `name`. Returns 201 when new, 200 otherwise |
| DELETE | `/v1/devices/{id}` | Remove the device and end its stream. Safe to repeat |
| GET | `/v1/devices/{id}/stream` | Receive alerts as server-sent events |
| POST | `/v1/devices/{id}/confirmations` | Body: exactly `eventId` and `generation`. Returns `confirmed` |
| POST | `/v1/devices/test-alert` | Send a test alert to all of the person's own devices. No body. Returns `eventId`, `sequence`, `createdUtc` and `created` |

Errors besides those in [API.md](API.md): 404 `device_unavailable` when the device is not registered or was removed, and 409 `device_limit` at eight devices. A 503 on the stream means that the server is full or its storage is unavailable.

## For app developers

1. Create a random UUID once and register it. Repeating the request is safe.
2. Open the stream. Each alert is one `notification` event whose data holds `eventId`, `generation`, `sequence`, `topic`, `payload`, `createdUtc` and `publisher` (`id` and `name`). Lines that start with `:` only show that the connection is alive.
3. Store the alert, then confirm it. `confirmed: false` means that it came too late or was already confirmed. Keep the alert.
4. When the stream ends, get a fresh token if needed and reconnect, waiting longer after each failure. Streams end on purpose: after 30 minutes by default, when the token expires, when an alert is not confirmed in time, and when the same device connects again.
5. After reconnecting, read `GET /v1/notifications` from the last sequence you processed there. Keep that cursor separate from alerts received on the stream, because those can skip ahead. Ignore event IDs you already have.
6. On `device_unavailable`, stop. The recipient removed this device. Register again with a new ID only after they sign in again.

## Test alert

A person can see for themselves whether alerts arrive. The test takes the same way as every other alert: inbox, consent, queue, stream and confirmation. An app that receives the returned `eventId` knows that it works.

- **Fixed words.** The database holds the title and text, so nobody can use this to send a message. It comes from the source "Notify" with the topic `notify/test`.
- **Asking is the consent,** for this source only. The consent history records it once. The source is not listed among the choices, because no login can ever publish under its identity.
- **It also comes during quiet hours,** because the person is waiting for it. A test that arrives therefore does not prove that quiet hours are off.
- **Limits.** Asking again within ten seconds returns the same alert with 200 and `created: false`. After twelve in an hour the answer is 429 `rate_limited`. Each test stays in the inbox until the person deletes it.
- 404 `test_alert_unavailable` means that an operator's own source in this tenant is already called "Notify". Rename that source.
- A server from before migration 013 answers 404 or 405.

## Removing a lost phone

Removing a device ends its stream at once on the same server, and at the next check (25 seconds by default) on any other server. The ID can never return.

**This does not sign the phone out.** A device ID is not a credential. A phone that still holds a valid sign-in could register under a new ID or read the inbox. For a lost phone, also end its session in Identity.

## Host duties

- Register one `DeviceHub` and share it with the `DeliveryWorker`.
- Use a token validator that sets the ticket's `ExpiresUtc`. Without it, only the maximum duration ends a stream.
- Turn off response buffering and idle timeouts under 60 seconds in any proxy in front.
- Limit connections. Call limits are built in; see [OPERATIONS.md](OPERATIONS.md).

## Migration 010

Adds the device table, four recipient functions and `use_devices` on `read_grant`. That setting is off, also for everyone who can already read an inbox. `prepare_delivery` is replaced with the same checks and three more columns: sequence, publisher and publisher name. Workers from before this version keep working, because they select columns by name.

Rollback: stop the host, restore `prepare_delivery` from 004, then drop the four functions, the helper, the table and the column. Registrations are lost and devices register again.

## Migration 013

Adds one recipient function for the test alert, forbids grants under Notify's own identity, and leaves that source out of the consent list. No event, consent or grant changes. The previous adapter keeps working after 013. Apply it before the matching adapter.

Rollback: restore `list_delivery_consent` from 012, then drop `send_test_alert` and the constraint `publish_grant_not_notify`. Test alerts, their consent and the name "Notify" may stay. No rollback has been tested.

## Verification

`tests/postgres/devices.sh` and `test-alert.sh` cover the database rules. `DeviceHttpFixture` runs the whole path on loopback: publish over HTTP, database, worker, stream, confirmation. It uses synthetic clients and random fixture tokens. No physical phone, proxy, mobile network or real token has been tested.
