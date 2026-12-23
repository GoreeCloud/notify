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

Errors besides those in [API.md](API.md): 404 `device_unavailable` when the device is not registered or was removed, and 409 `device_limit` at eight devices. A 503 on the stream means that the server is full or its storage is unavailable.

## For app developers

1. Create a random UUID once and register it. Repeating the request is safe.
2. Open the stream. Each alert is one `notification` event whose data holds `eventId`, `generation`, `sequence`, `topic`, `payload`, `createdUtc` and `publisher` (`id` and `name`). Lines that start with `:` only show that the connection is alive.
3. Store the alert, then confirm it. `confirmed: false` means that it came too late or was already confirmed. Keep the alert.
4. When the stream ends, get a fresh token if needed and reconnect, waiting longer after each failure. Streams end on purpose: after 30 minutes by default, when the token expires, when an alert is not confirmed in time, and when the same device connects again.
5. After reconnecting, read `GET /v1/notifications` from the last sequence you processed there. Keep that cursor separate from alerts received on the stream, because those can skip ahead. Ignore event IDs you already have.
6. On `device_unavailable`, stop. The recipient removed this device. Register again with a new ID only after they sign in again.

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

## Verification

`tests/postgres/devices.sh` covers the database rules. `DeviceHttpFixture` runs the whole path on loopback: publish over HTTP, database, worker, stream, confirmation. It uses synthetic clients and random fixture tokens. No physical phone, proxy, mobile network or real token has been tested.
