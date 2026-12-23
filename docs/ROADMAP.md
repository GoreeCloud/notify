# Roadmap

- P0: audit pinned engine, dependency licensing, code and supply chain; first offline slice (this branch).
- P0: qualify minimal Notifo event/persistence/scheduler components; PostgreSQL preferred pending review; safe schema migration and transactional outbox; synthetic crash/restart and duplicate tests.
- P0: define versioned authenticated API and publisher/recipient isolation; test authorization negatives, consent and replay; no live service until qualified.
- P1: original Android/Kotlin, Linux/Qt and web clients; native background behavior and physical tests. iOS, Windows and macOS follow.
- P1: provider adapters, delivery receipts, escalation, preferences, automation, operational monitoring and recovery. Review Apprise provider-specific need.
- P1: integrate MIPS and applicable AI; verify actual contracts and negative controls.
- P2: Pulse, Studio, Guardian, Replay, Focus, Actions, Digest, Bridge, Timeline, Intelligence. Candidate qualification and controlled migration only after applicable checks.

P0 progress: durable internal SQL foundation implemented and locally qualified. Next: least-privilege service/worker role separation, parameterized .NET PostgreSQL adapter with audited pinned dependencies, verified identity/consent API boundary, retention and provider-specific idempotency. Full upstream event/provider qualification remains open.

P0 database access increment: scoped publisher/recipient/worker wrappers and revocation fixtures. Next: reviewed parameterized .NET PostgreSQL driver, verified Identity authentication and server-derived grant provisioning, bounded API and consent/receipt checks before provider I/O. No service or live integration yet.

P0 .NET PostgreSQL adapter implemented and locally verified. Remaining P0: verified Identity token/session contract, trusted capability-specific pool/provisioning and endpoint configuration, versioned bounded authenticated HTTP API, delivery-time consent and worker payload retrieval. Full Notifo provider extraction and real MIPS qualification remain open.

Secure storage connection admission implemented and verified in the isolated TLS/SCRAM fixture. Next: reviewed Identity authentication-to-principal contract, bounded versioned HTTP API and secure pool lifecycle/provisioning. Do not enable external routes or claim actual MIPS integration until the respective contracts are qualified.

REST API v1 candidate has a locally tested HTTP endpoint module. Remaining P0: qualified Identity access-token validation and issuer/subject-to-principal mapping, trusted pool lifecycle and explicit production host configuration; rate/concurrency limits and security qualification. No production startup or deployment.

The explicit stream resolver is now implemented in the REST draft. Remaining activation gates: maintained resource-server token validation against an approved Identity issuer and audience, trusted host configuration, grant rotation/revocation and pool lifecycle, global resource limits and runtime qualification.

The sender for connected devices and its endpoints (registration, removal, stream, confirmation) are implemented and tested with synthetic clients. The Android client signs in through Identity and is tested on emulators. Next: its approved registration, a host, and tests on a physical phone. See CONNECTED-DELIVERY.md, DEVICES.md and ANDROID.md.

Delivery consent and payload preparation candidate independently tested on protected main baseline (separate from REST draft). Next: reviewed provider engine extraction/qualification, channel/device subscriptions, retention for finished outbox rows and history, bounded delivery processor, provider idempotency and failure recovery, Identity activation. No external sender.

The access-token check and the five approved permissions are implemented and tested with an in-memory issuer. Next: run the check against the real Identity engine, then an approved issuer and a host. See SIGN-IN.md.

Call limits and grant changes without a restart are implemented and tested. The access-token check also passed against the real Identity engine. Next: a host that uses these parts, still without a live issuer. See OPERATIONS.md.

The server program puts the finished parts together and is tested as a container with a disposable Identity engine and database. Next: the sign-in address for apps from PR #17, then a staging plan with a verified backup. Real use still waits for an approved Identity. See SERVER.md.

Copying the running database and restoring it under the real server are tested. Next: a package for a private trial with made-up accounts, rehearsed on a disposable machine. See BACKUP.md.

A sender for servers and scripts is implemented and tested against the real server. Next: a real host and an approved Identity, then a service account for each GoreeCloud server. See clients/sender/README.md.

The private trial package installs, checks, copies, restores and removes everything with made-up accounts, and is rehearsed twice on a disposable machine. Next: founder approval to install it on Home Server for seven days. See trial/README.md.

Quiet hours are implemented and tested on the server. Next: a screen for them in the Android app, once the sign-in work of PR #17 is merged. See QUIET-HOURS.md.
