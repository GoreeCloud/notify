# Consent-gated delivery foundation

Original MIT development increment. Migrations 004 and 005 follow 001–003. Migration 004 creates an empty private delivery-consent table and two restricted worker functions. It does not create users, provider credentials, subscriptions, actual consents, or a network sender. Existing events and outbox rows are preserved. No live migration has been applied.

## Admission contract

Delivery consent is distinct from publication authorization and inbox replay. An authorized recipient session (see CONSENT.md) or a trusted administrator must explicitly configure a grant for the exact tenant, recipient, publisher and canonical topic. Enabled defaults to false and the finite allow_since timestamp must be supplied explicitly. Only events created at or after that timestamp qualify; granting access to historical queued events requires a deliberate start-time choice. No hierarchy, wildcard, implicit consent or automatic migration. Workers, publishers and recipients cannot read or mutate this table directly.

- ClaimDeliveryAsync calls notify_access.claim_delivery with typed parameters. An active authenticated tenant worker may claim one eligible job. Disabled, absent, not-yet-effective, locked or out-of-scope consent rows are skipped without consuming attempts. Competing workers use SKIP LOCKED, bounded leases and a new generation, with the worker identity set atomically.
- PrepareDeliveryAsync calls notify_access.prepare_delivery with exact scope/event/generation. It verifies active worker membership, matching owner identity, unexpired leased row and current consent. It locks grant, lease and consent rows, rechecks the deadline after obtaining consent, and returns only topic, cloned JSON payload and UTC creation timestamp. Null means no authorized payload. Never send when null or an error is returned. No arbitrary payload query or raw event table access is granted.
- Consent revocation and preparation are transaction-ordered. If revocation commits first, no payload is released; if preparation wins, already handed-off bytes cannot be recalled. Network I/O must remain outside the database transaction. This is not instantaneous cancellation of a previously admitted provider operation. The future sender must minimize the handoff window, recheck immediately before provider I/O, use bounded timeouts and provider idempotency, and handle ambiguous outcomes honestly.
- The new content wrapper does not disclose secrets in its ToString representation; callers must still avoid explicit serialization/logging of payloads. Prepared content stays in trusted worker memory, not diagnostic logs.

Migration 005-retire-legacy-claim.sql removes the older identifier-only claim, and ClaimAsync is removed from the adapter. ClaimDeliveryAsync is the only claim path. Migration 007 adds a form that is limited to named recipients and applies the same consent rules; see CONNECTED-DELIVERY.md. The old path ignored consent: a worker could spend all five attempts on an event the recipient had never consented to and leave it dead, so later consent could not deliver it. The fixture reproduces that before applying 005.

- 005 drops notify_access.claim without CASCADE, so an unexpected dependent object blocks the whole migration for review. It also revokes the raw notify.claim from the definer owner. The raw function remains for the disposable storage fixture and database administrator only.
- No outbox row is changed. A lease taken before the migration can still be finished by its owner or expire normally. Events already dead from the old path are not revived; an administrator must review those separately.
- Order: stop workers that call the old claim, apply 005, then start workers on ClaimDeliveryAsync. An old worker left running fails on every claim and cannot reserve events.
- Reversal: recreate notify_access.claim from 002-access.sql with its owner, PUBLIC revocation and worker grant, and grant notify.claim to notify_access_owner. That reopens the consent bypass, so use it only with delivery stopped.

### Held-event expiry

An event without covering consent waits as held. A recipient's later grant never covers earlier events (CONSENT.md), so old held events could only ever be delivered if an administrator backdated consent. Until then they slow every claim, including empty ones.

Migration 008 adds `expire_held`, called through ExpireHeldAsync. (Number 007 is reserved for the device sender, which this does not depend on.) It moves held events older than a chosen age to the final `expired` state in batches of up to 1,000, oldest first.

- **The inbox is unaffected.** Events stay readable through replay. Nothing is deleted.
- **Consented events are never expired,** however old, so an outage cannot discard them.
- **Abandoned leases are included.** If consent was revoked while a worker held an event, no later claim could pick it up and it stayed leased forever. Exhausted leases still belong to `reap`.
- **Expiry is final.** Later consent, even backdated, does not bring an event back.
- **The operator chooses the age,** from one hour to 365 days. There is no default. 24 hours is a reasonable start, leaving a day to correct a consent mistake as administrator.
- **Nothing calls it yet.** The future delivery worker must run it on a schedule until a call returns less than its limit.

Measured on one development machine with PostgreSQL 16, one recipient and an idle claim: about 287 ms with 100,000 held events, 41 ms with 10,000, 11 ms with 1,000 and 5 ms with none. Clearing 100,000 took 100 batches and under 6 seconds. Treat these as relative, not as capacity figures.

008 changes no existing row, but rebuilding the state check briefly locks and scans the outbox. To reverse it, drop the function; the `expired` state must stay allowed while any row uses it.

Retention for finished outbox rows and consent history is described in [RETENTION.md](RETENTION.md). Inbox events are kept until the recipient deletes them.

### Current limits

Existing finish is a trusted worker acknowledgement, not independent evidence that a provider accepted anything. Current consent gate is publisher/topic/stream specific, not channel/device specific; future subscription and device-level rules, delivery-time policy and privacy review are required before external delivery.

## Verification

On an authorized isolated Linux Docker host, run bash tests/postgres/run.sh and bash tests/postgres/run-adapter.sh. PostgreSQL 16.16 fixture verified deny-by-default, exact scope, explicit consent start time, no attempt consumption on held events, restricted payload retrieval, worker/lease ownership, revocation-first and preparation-first transaction races, expiry recovery, one concurrent eligible claim, skipped locked consent, and expiry while waiting on consent. All previous persistence, access, upgrade and crash checks passed. The .NET TLS fixture passed 16 new delivery assertions plus 52 adapter and 23 TLS checks (91 total), including synthetic completion and redacted ToString. Compilation zero warnings/errors; unchanged locked package audit and signatures passed. No provider was contacted. The separate REST/Identity draft is not part of this branch. No production credential, live data, migration, delivery, release or MIPS integration is qualified.

Rollback before deployment: discard or review-revert this candidate without changing protected main. Before any actual migration, require approved data preservation/backup, validated grant provenance, upgrade and recovery evidence, and a reviewed downgrade plan that does not lose consent records.
