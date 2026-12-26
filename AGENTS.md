# Notify engineering scope

This repository owns the independent Notify source, imported Notifo subset, offline CLI, and internal PostgreSQL foundation. Public repository instructions contain no private infrastructure or account configuration. Use operator-controlled deployments; no fallback to a maintainer endpoint.

- Review README, SECURITY.md, docs/IMPORTS.md, docs/PERSISTENCE.md and docs/ACCESS.md.
- Preserve upstream notices and verify `sha256sum -c engines/notifo/MANIFEST.sha256`.
- Run `dotnet run --project tests/Notify.Tests -c Release` with .NET 10 and `bash tests/postgres/run.sh` on a Docker-capable isolated Linux development host. Never run fixture SQL against a live database. Both GitHub checks are required on reviewed PRs.
- Never grant runtime users raw internal function or table access; derive scope from authenticated principals, lock grants before admission, use bounded inputs, and test denied paths and concurrency.
- Do not claim an operational Identity, MIPS, provider, native client or release without verified evidence. Review dependency provenance and licensing before imports. No secrets, private data or production changes in public source.
- GitHub owns source and exact revision evidence; the operator's authorized canonical documentation and work management records own project documentation and tasks.
- Done means actual functionality, relevant passing regression/negative checks, reviewed PR, updated docs and exact source/readback evidence. Deployment and release acceptance are separate.

- For database adapter changes, also review docs/ADAPTER.md and run bash tests/postgres/run-adapter.sh. Restore only the adapter's exact locked packages from the explicit source configuration; do not add network dependency to the offline core or CLI. Never log raw connection strings, provider errors, or parameters.

- Storage host configuration uses SecureConnection with explicit operator-owned endpoint, CA and scoped login; do not use test-only trust settings outside the disposable fixture. Never log connection strings or secret material. The adapter fixture includes TLS/SCRAM qualification and point-in-time role admission checks.

- Review docs/API.md for the REST endpoint module. Run bash tests/postgres/run-adapter.sh (includes real isolated HTTP checks). Never promote the disposable fixture authentication handler, accept caller-controlled identity/scope, or ship an implicit issuer or endpoint. Production activation requires qualified Identity and trusted host configuration.

- The REST draft's IssuerStreamAuthorizer requires verified raw issuer/subject claims from the qualified host scheme and explicit grants with distinct AdmittedStorage handles. Never use the test bearer handler outside the fixture; validate token purpose and all cryptographic claims in a maintained library before resolving grants.

- Review docs/DELIVERY.md for consent-aware claim/preparation. Run both PostgreSQL fixtures. ClaimDeliveryAsync, in both its forms, is the only claim path; do not reintroduce a claim that skips consent. Never treat publication consent or synthetic acknowledgement as provider delivery authorization. No provider I/O without current consent and a qualified worker/provider contract.

- Review docs/CONSENT.md before changing consent. Keep consent per publisher and topic, never retroactive, and never granted to an unnamed publisher. Do not let inbox read access imply consent management.

- Review docs/CONNECTED-DELIVERY.md before changing Notify.Delivery. Count an event as delivered only after a device confirms it. Release a lease only when nothing can have left. Pass DeviceHub.Connect only values from a verified identity.

- Held-event expiry must never touch an event that current consent covers, and never delete inbox events. See docs/DELIVERY.md.

- Review docs/DEVICES.md before changing device endpoints. A test alert keeps its fixed words, its limits and its own source. A migration must leave the previous server version working, because an update can go back. A device ID is not a credential. Do not let inbox access imply device use, keep the regular check on open streams, and never let a removed ID return.
- Review docs/DELETION.md before changing deletion or publish. A publisher retry must never restore a deleted event, and deletion records must never hold topic or content.

- Review docs/RETENTION.md before changing cleanup. It must never remove inbox events, unfinished deliveries or the latest consent entry, and periods change only through a reviewed migration.

- Review docs/ANDROID.md before changing clients/android. Confirm an alert only after storing it, and announce it once. Sign in only through the browser and Identity, keep tokens encrypted, and never treat an outage as a sign-out. Never add a built-in server address, an outside push service, or alert content in logs. Run tests/android/e2e.sh for changes to receiving.

- Review docs/SERVER.md before changing src/Notify.Server. Never add a default address, a plain HTTP listener, settings from the environment, or a secret in the settings file or log. A failed reload must change nothing. Housekeeping must not remove records unless the operator turned it on. Run python3 tests/server/run.py.

- Review docs/BACKUP.md before changing how alerts are numbered or how grants refer to logins. A restored copy must never make a phone miss alerts silently.

- Review clients/sender/README.md before changing the sender. It must store an alert before sending it (only a disk that takes nothing allows a single try without), repeat it with the same key and text, and never show alert text, a token or a secret.
- Review trial/README.md before changing trial. It must never use real accounts, listen beyond this computer, write a copy to the computer's own disk, or delete anything that it did not make. Run it only through the hosted rehearsal unless the founder approved an installation.

- Review docs/QUIET-HOURS.md before changing migration 012 or claims. An alert that waits must keep its attempts, a sender must not be able to break quiet hours by itself, and a lost time zone must never hold alerts back.
