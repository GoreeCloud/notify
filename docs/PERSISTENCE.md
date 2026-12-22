# Persistence and outbox foundation

This is original GoreeCloud PostgreSQL SQL, not the full imported Notifo scheduler. The pinned upstream EFEventRepository and EFSchedulerStore were reviewed: they require EF Core, NodaTime, domain types and other dependencies. The inspected scheduler claims by versioned update but completion/retry target IDs without an explicit returned lease generation. This slice uses PostgreSQL row locks, an atomic event/outbox transaction and generation-fenced worker leases to address replay ordering and stale-worker completion. Further qualified Notifo event and provider source remains planned. No upstream source was copied in this increment.

## Contract and limits

- Single recipient per publication; idempotency scoped to tenant + recipient + publisher + opaque key. Canonical topic and JSON object validated; identical JSONB payload and topic return existing event/sequence, conflicting request fails. Multi-recipient fanout, delivery consent resolution and input-size rejection before JSON parsing are future API responsibilities.
- A locked per-recipient stream counter serializes committed publications and rollbacks. Replay uses a scoped cursor and bounded page size. This avoids a sequence allocation/commit ordering gap, at the cost of contention on high-volume recipient streams. Benchmark before scaling.
- An outbox claim takes a bounded lease with a monotonically increasing generation, using SKIP LOCKED. Expired claims can be recovered; old generations or expired leases cannot finalize. Up to five attempts; explicit retry delay 1–3600 seconds; bounded reaping of exhausted leases. No automatic background worker or delivery side effect.
- Dispatched means the worker reported provider acceptance only. Fencing prevents stale database completion, not duplicate provider calls following a crash; external delivery is at least once, subject to provider idempotency and future receipt reconciliation. No guarantee of receipt/display/acknowledgment.
- SQL functions are internal, security-invoker, and PUBLIC has no schema/table/function access. The fixture verifies untrusted-role denial; caller-supplied UUIDs are NOT identity or authorization. No service role grants, RLS or authenticated API are installed. A future API must derive publisher, tenant and recipient scopes from verified grants and use parameterized calls; workers need separately restricted capabilities. Do not grant this schema directly to users.
- No production migration, transport, retention/deletion workflow, backup/restore, encrypted application payload, quotas or MIPS integration. Payloads are synthetic in tests; production privacy and retention design required before operation.

## Verification

PostgreSQL 16.16 pinned OCI digest in tests/postgres/run.sh. Network-none, no published ports, no host-service mounts, ephemeral anonymous database volume, synthetic records and test-only local trust. Run in a Docker-capable isolated development host:
```sh
bash tests/postgres/run.sh
```
Fixture exercises publication, duplicates/conflicts, invalid input, rollback, recipient/tenant scope, replay pagination, lease claims, generation fencing, retry delay, exhaustion, untrusted role denial, separate-session duplicate publication and competing claims, actual lock observation for commit-order replay, abrupt database termination, committed event/outbox recovery, uncommitted rollback and subsequent gap-free publication. Disposable container and its volume are removed by exact ID. Hosted verification is distinct from local evidence.

The separate migration 002-access.sql adds restricted capability groups and scoped wrappers (see ACCESS.md). The underlying functions remain private. The original fixture continues to test raw storage as the disposable owner; the access fixture exercises actual restricted sessions. No external API or production credentials are installed.

Migration 003-invariants.sql requires payload container depth <=32 and no worker identity on a non-leased outbox row. It preserves event records and retry/generation metadata; incompatible old payloads block the transaction. The fixture verifies both migration refusal/rollback and valid-data upgrade. Apply only after qualified backup and migration review. See ADAPTER.md.

Migration 004-delivery-consent.sql development candidate adds private explicit delivery-consent grants and restricted claim/preparation wrappers; no existing data is deleted or converted into consent. Migration 005-retire-legacy-claim.sql removes the identifier-only claim wrapper and changes no rows. See DELIVERY.md for scope, upgrade order and transactional revocation semantics. No live migration.
