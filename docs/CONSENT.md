# Recipient consent management

Recipients decide which publishers may deliver to them. Consent is per publisher and topic, so agreeing to security alerts from one app does not allow them from any other app. Migration 006 follows 001–005.

## Rules

- **Off by default.** Nothing is delivered until the recipient grants consent.
- **Granting starts now.** Events published earlier are never delivered retroactively, including after revoking and granting again. They stay in the inbox and can still be read through replay.
- **Revoking takes effect at once.** A revocation that commits before content is released stops that delivery, even if a worker already holds the event. Content already handed to a worker cannot be recalled.
- **Publishers must be named.** An operator sets each publisher's display name. Consent cannot be granted to an unnamed publisher.
- **Revoking always works,** even if the publisher has been withdrawn.
- **One exception for Notify itself:** asking for a [test alert](DEVICES.md#test-alert) is the consent to receive it. No other source gains anything.
- **Repeating a choice changes nothing** and keeps the original start time.

Names are 1–80 characters, normalized, and unique within a tenant ignoring case and compatibility forms. Control, invisible and direction-changing characters are rejected. Look-alike letters from different alphabets are not detected, so operators must review names.

## Who can change consent

Changing consent needs `manage_consent` on the recipient's `read_grant`. It defaults to false, and existing inbox readers do not gain it. The REST module uses a separate `ManageConsent` operation with its own database login, so an inbox-only client cannot change consent. Publishers and workers cannot list or change it.

## Record of changes

`delivery_consent_history` records each grant, revocation and removal with the publisher name at the time, the database login and the timestamp. A trigger writes it, so direct administrator changes are included. Runtime roles cannot read, edit or delete it. A superuser still can, and `TRUNCATE` is not recorded. Changes made before migration 006 are not in it. Older entries can be removed after 2 years, but never the latest one for a publisher and topic (RETENTION.md).

## REST API

| Method | Route | Contract |
| --- | --- | --- |
| GET | /v1/delivery-consents?limit=20 | Publishers and topics the recipient can decide about, with `enabled`, `allowSinceUtc`, `canEnable` and `duringQuietHours`. Pass both parts of `nextCursor` as `afterPublisher` and `afterTopic`; null means the end |
| PUT | /v1/delivery-consents | `publisher` (UUID), `topic`, boolean `enabled` and, if wanted, boolean `duringQuietHours` ([QUIET-HOURS.md](QUIET-HOURS.md)). Returns the resulting state and whether it `changed` |

Granting to an unknown, withdrawn or unnamed publisher returns 404 `consent_source_unavailable` in every case. Authentication, body limits, strict JSON and other errors match [API.md](API.md). Replay results now also include `publisher` with `id` and `name`; the name is null when unset.

## Upgrade and reversal

006 changes no consent, event or outbox row. It drops and recreates `notify_access.replay` with two extra columns at the end. Without CASCADE, an unexpected dependent object blocks the migration. Any EXECUTE permission an operator granted on `replay` beyond the standard recipient group must be granted again. Apply 006 before deploying the matching adapter, which reads the new columns; the previous adapter keeps working after 006.

After upgrading, set publisher names, then set `manage_consent` for the logins that should have it.

To reverse, remove those logins, restore `replay` from 002, and drop the two consent functions, the trigger, `manage_consent` and `publisher_profile`. Keep `delivery_consent` and export its history first. No reversal has been tested.

## Not included

Consent per device or channel, a consent screen, notifying recipients of changes, rate limits on changes, and any sender. Production use also needs token validation and a host.
