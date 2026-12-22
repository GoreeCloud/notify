# Architecture

Original clients/CLI -> versioned GoreeCloud API -> authorization and orchestration -> internal engine adapters -> Notifo domain/event/queue/persistence and selected channel providers. Optional isolated Apprise worker only if a concrete gap warrants it. PostgreSQL candidate owns durable notification data; clients synchronize scoped preferences/read state through Open Sync, not direct engine access. Initial slice is an offline C# library and CLI; no API listener or provider credentials exist.

Security boundary: canonical topic matching is not authorization. Derive authorization and consent from verified authoritative context. Lowercase ASCII and segment limits are a deliberate GoreeCloud API constraint; use explicit scoped grants, never raw prefix authorization. Sticky deny and quiet-hours hold are independent of provider state. Unknown receipt state cannot satisfy a conditional send. Caller inputs are synthetic in the library preview; external requests must not set trust decisions. No production integration implied.

Storage increment: original PostgreSQL internal schema with per-recipient serialized publication, atomic outbox, bounded replay and generation-fenced leases; details and limitations in PERSISTENCE.md. No direct client grants or external API.

Internal authorization boundary: fixed SECURITY DEFINER wrappers with dedicated non-login owner, operator-administered grants bound to role identity, scoped runtime capabilities, no raw table grants to callers. Future verified Identity adapter must derive scopes, not trust request fields. See ACCESS.md.

Application adapter: capability-specific NpgsqlDataSource supplied by trusted host configuration; fixed parameterized notify_access calls only. No shared principal across untrusted callers or direct underlying SQL. See ADAPTER.md for error, cancellation and credential boundaries.

Trusted storage host connection admission: explicit endpoint, operator-injected credentials and CA, VerifyFull TLS, required SCRAM channel binding, bounded capability-specific pool, actual login and role checks. This is a point-in-time database identity admission check, not application authentication or complete privilege audit. Existing scoped database authorization remains authoritative per operation. See ADAPTER.md.

REST API v1 candidate: ASP.NET Core endpoint library, mandatory named host access-token policy plus authenticated principal, trusted operation-specific stream resolver, scoped storage adapter. No deployment host, production token validation, or resolver implementation supplied. See API.md.

The API's trusted authorization resolver binds exact raw issuer and subject plus operation to an immutable grant snapshot with distinct admitted database login names. It does not validate tokens or manage live grants. See API.md.

Delivery path candidate: private opt-in consent record -> consent-aware claim -> current consent and lease-owner recheck -> trusted worker payload. Provider I/O, channel/device consent and worker lifecycle remain gated. See DELIVERY.md.
