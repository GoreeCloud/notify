# Notify v1 development API

This standalone protocol does not require ntfy. It is not yet stable or compatible with ntfy.

- GET /healthz: process/storage-fault status only. No message content or credentials.
- POST /v1/topics/{topic}/events: bearer token with exact write grant; JSON body with required message (1–4096 UTF-8 bytes), optional title (up to 256 bytes), priority 1–5 (default 3). Returns HTTP 201 with event ID, topic, timestamp, title, message and priority after snapshot sync.
- GET /v1/topics/{topic}/events?after=ID&limit=50: bearer token with exact read grant. Returns ordered events and next_cursor. Omit after for first retained page; subsequent polls use next_cursor. Limit 1–100; 410 means the retained history of this topic has advanced past the cursor. Report the gap and explicitly restart from retained history. Cursor and event ID are local to one exact topic; never reuse across topics or databases. Storage v2 refuses v1 snapshots.
- 401 unauthenticated, 403 ungranted topic, 400 invalid input, 413 oversized body, 415 unsupported content type, 503 busy/storage failure. A failed or disconnected publish may have committed; do not automatically retry; see idempotency.md for explicit bounded keys.

Topics are exact case-sensitive ASCII identifiers (1–64 characters, alphanumeric first, then letters/numbers/underscore/hyphen). Tokens are 256-bit random values encoded as 64 lowercase hex characters. Store only SHA-256 digests on the server; file mode 0600; no wildcard permissions. Generate locally and transport privately. Rotate by replacing configuration and restarting; local password sessions are described in password-sessions.md.

Storage is a single-process Linux-only private directory with an exclusive advisory lock, fsynced atomic snapshots, a 64-event cap per topic and 16 total configured/retained topics, and monotonic topic-local IDs across normal restart. Oldest events are evicted only within their own topic; this is **not** a backup, time-based retention policy, or delivery acknowledgment. Optional authenticated encryption at rest is available; see encryption.md. Protect the host and backups. Snapshot rewrite is bounded but not designed for high throughput. Do not edit the state file or run multiple replicas. A failed post-rename directory sync puts the server into fail-closed mode.

Local HTTP only, numeric loopback bind. A future domain deployment requires a verified TLS reverse proxy, request/rate limits, Compose/Podman/GoreeCloud Containers packaging, recovery qualification, and policy review. No public listener or production deployment is supplied. No automatic links/actions, telemetry, push provider, attachment handling, webhooks, or emergency delivery guarantees.

## Integration contracts

GoreeCloud UI supplies the pinned Android theme adapter; GoreeCloud Identity owns identity integration; GoreeShield owns privacy and retention policy; Wardveil owns security policy and threat protection; GoreeCloud Mesh owns cross-service integration. The preview uses isolated local token grants; no full MIPS integration is claimed.
