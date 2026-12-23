# Delivery to connected devices

Original MIT development increment: the `Notify.Delivery` library and migration `007-connected-delivery.sql`. It delivers consented events to the recipient's own devices over connections that those devices opened. No outside push service is involved. The endpoints that devices use are in [DEVICES.md](DEVICES.md). There is no host or phone app yet, and nothing has been deployed.

## How it works

1. The host authenticates a device and calls `DeviceHub.Connect` with the tenant, recipient and device ID. The hub trusts those values, so they must come from a verified identity and never from the request.
2. `DeliveryWorker` asks the hub who is connected and claims a due event for those recipients only.
3. It fetches the content through `PrepareDeliveryAsync`, which checks consent and the lease again, and hands it over at once.
4. Each connected device receives the event. The first confirmation marks it delivered.

| Situation | Result |
| --- | --- |
| No device connected | The event waits. No attempt is used. |
| The recipient has quiet hours | The event waits and uses no attempt, unless its source may deliver then. See [QUIET-HOURS.md](QUIET-HOURS.md). |
| Device leaves before the handover | The lease is released and the attempt is given back. |
| Consent withdrawn before the handover | Nothing is sent. |
| Handed over, no confirmation in time | The attempt counts, the device is disconnected, and the event is retried after 5 s, 30 s, 2 min, then 10 min. |
| Five handovers without confirmation | Delivery stops. The event stays in the inbox and can still be replayed. |
| Worker stops during a handover | Unknown outcome, so the attempt counts. |
| Confirmed, but the result could not be stored | The device may receive the event again. |
| Worker grant missing or revoked | `RunAsync` throws instead of retrying. |

## What a device must do

- Ignore an event ID it has already shown. Delivery is at least once.
- Confirm only after storing the event, using the event ID and generation it received.
- Sort by sequence. Order of arrival is not guaranteed.
- After reconnecting, use replay to fetch anything it missed.

## Migration 007

Adds `notify_access.claim_delivery(uuid,integer,uuid[])`, which claims only for the named recipients (1 to 256), and `notify_access.release_delivery`, which returns a live lease and its attempt. Only workers may call them. The consent rules are those of migration 004. No existing row or function changes. A released generation is never reused. A worker must not release a lease once content may have left.

Rollback: stop the workers, then drop both functions.

## Limits

- Connections are held in one process. Several hosts for the same tenant would each reach only their own devices.
- New events are found by polling, every two seconds by default, and only while a device is connected.
- Consent applies to a publisher and topic, and covers all of the recipient's own devices. There is no per-device choice yet. An outside push provider needs its own consent and review.
- Limits: 8 devices per recipient, 1024 per hub by default, 16 queued events per device.

## Verification

`bash tests/postgres/run.sh` covers the migration. `bash tests/postgres/run-adapter.sh` runs the worker and hub against PostgreSQL over verified TLS with synthetic devices in the same process. The network stream has its own fixture; see DEVICES.md. No physical device has been tested.
