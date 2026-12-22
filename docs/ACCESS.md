# Scoped database access foundation

Original MIT-licensed PostgreSQL migration 002-access.sql creates a non-login definer owner, three non-login runtime capability groups, and operator-administered grant tables. No actual credential or runtime login is installed by the migration. Apply only to a dedicated Notify database after review, following 001. Cluster-wide role names must be reserved by the operator; a collision fails the migration transaction rather than modifying an existing role. Roll back via a reviewed migration or disposable database restore, not ad hoc privilege changes.

## Boundary

The fixed SECURITY DEFINER wrappers use session_user and both PostgreSQL role OID and name, fully qualified objects, a fixed search path, restricted owner privileges, and explicit scoped grants. No caller supplies a publisher identity. Exact topic, tenant, recipient and consent must match. Recipient replay is separately scoped. Worker claim/reap is tenant-scoped (migration 005 replaces the original claim with the consent-aware claim_delivery, see DELIVERY.md); finish requires the worker's exact session identity and lease generation. Workers receive identifiers only, not notification payload. Runtime capability groups cannot access raw tables, grant tables or underlying internal functions. No shared login should be handed to end users; role provisioning and service authentication belong to the future verified Identity/API boundary.

Authorization locks the matching grant row through transaction commit. Revocation committed first denies waiting admissions; an already-admitted operation can finish before revocation commits. This is a database transaction guarantee, not cancellation of prior network calls or data already read. Role deletion/recreation requires operator reconciliation; stale grants are not inherited by a same-name role with a new OID. External consent and provider authorization must be rechecked before actual provider I/O; the publication consent flag alone is not delivery consent. No provider access, user self-enrollment, token handling, real credentials, runtime role grants or live deployment is included. A future adapter must use parameterized calls, bounded timeouts and transaction scopes. No claim that application-level authentication, actual Identity integration, or Wardveil/GoreeShield enforcement is complete.

## Qualification

The PostgreSQL fixture applies migration 002 after the existing concurrency and crash tests. Creates disposable restricted logins with synthetic data and a network-none database. Tests permitted publication/replay; no grant, wrong scope and topic, incorrect role, direct access, grant modification, session spoof, consent change, revoked reader and worker, competing worker and stale generation denial, both observed revocation lock orderings, and recreated principal rejection. No production access changes. See tests/postgres/access.sh and access-setup.sql. Fixture login trust is isolated test-only, not a production configuration.

Migration 006 adds manage_consent to read_grant, false by default, for recipient consent changes. Replay access alone does not allow them. See CONSENT.md.

Migration 009 adds delete_events to read_grant, false by default, for recipient deletion. Neither replay nor consent management allows it. See DELETION.md.
