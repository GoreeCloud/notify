# Features

Initial development slice: topic syntax validation, case-sensitive canonical IDs, segment-boundary matching, inherited channel policy, sticky deny, consent/auth gates, quiet-hour hold, bounded delays and explicit unseen/unacknowledged checks. CLI offline match only.

Planned: inbox and search; topics/subscriptions; durable events and queue; email, web push, SMS and native push; receipts and replay; scheduling, escalation, preferences, attachments, retention, rate limits, device revocation, diagnostics; native Android, Linux, web, iOS, Windows and macOS; SDK/API/MCP. Signature features: Notify Pulse, Studio, Guardian, Replay, Focus, Actions, Digest, Bridge, Timeline and Intelligence (consented AI). No planned capability is represented as implemented.

Database foundation: internal PostgreSQL event persistence, atomic outbox, scoped idempotency, replay sequence, fenced leases, bounded retry and dead-letter state; locally verified including concurrent sessions and abrupt database restart. No application-level DB adapter, authentication or provider delivery yet. See PERSISTENCE.md.

Database access increment: explicit authenticated-session publisher, recipient and worker capability separation; scope/consent checks, grant-row lock serialization and worker ownership fencing. See ACCESS.md. No external API or real Identity integration.

Application data adapter: actual .NET 10/Npgsql parameterized access to scoped publication, replay and worker wrappers; bounded inputs, safe error categories and cancellation. 39 isolated database integration assertions passed locally. See ADAPTER.md.

Corrected payload and lease invariants: duplicate-property rejection at raw adapter boundary, 32-container maximum persisted/replayed depth, stale worker identity removed on terminal transitions. Transactional migration and legacy-data refusal verified. Adapter fixture 52 checks.

Verified storage connection factory: explicit operator configuration, encrypted authenticated PostgreSQL connections, role admission, bounded pooling and sanitized failures. Isolated TLS/SCRAM fixture passed 23 checks plus 52 original adapter checks. No public HTTP listener or actual Identity integration.

Development REST API candidate: v1 publication and cursor replay, bounded body and pagination, strict JSON and scoped authorization, sanitized responses and no-store. 31 isolated real HTTP checks alongside the 75 adapter/TLS checks. Production authentication and hosting not qualified.

Development Identity consumer authorization: immutable explicit issuer/subject/operation mapping to admitted capability stores; ambiguous identities, cross-issuer subjects and shared login names refused. 27 resolver and 34 HTTP checks passed in disposable fixtures. Actual Identity token validation remains blocked.

Development delivery consent foundation: deny-by-default exact tenant/recipient/publisher/topic consent and explicit start time, consent-eligible claim and live owned lease payload preparation, actual revocation and lock races, 16 additional TLS adapter assertions. No external provider delivery.

Recipient consent management: list named publishers and grant or revoke delivery per publisher and topic, through the database, adapter and REST module, with a change history. No consent screen or production host. See CONSENT.md.

Held-event expiry: a worker can retire old undeliverable events in bounded batches while the inbox keeps them. Not scheduled yet, because no delivery worker exists. See DELIVERY.md.

Recipient deletion: permanently delete own notifications and stop their pending delivery, through the database, adapter and REST module. No client screen or undo. See DELETION.md.

Sender: a program for servers and scripts that keeps an alert until Notify accepts it, skips repeats of the same trouble, and reports failed services. Not installed anywhere. See clients/sender/README.md.

Retention cleanup: count or remove finished delivery records, old consent history and deletion records after fixed periods. Inbox notifications are never removed. Not scheduled. See RETENTION.md.

Quiet hours: one daily period in the person's own time zone in which alerts wait without losing an attempt, with exceptions for each source. Through the database, adapter and REST module. No screen in the app yet. See QUIET-HOURS.md.
