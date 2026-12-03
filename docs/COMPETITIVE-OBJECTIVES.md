# Competitive objectives

Reference alternative: ntfy (existing self-hosted service and independent client ecosystem). Additional evaluation targets: Gotify and other self-hosted notification platforms. These are evaluation candidates, not asserted parity comparisons.

| Objective | Measurable acceptance | Current gap |
| --- | --- | --- |
| Independent operation | All core delivery tests pass with no ntfy dependency | Development server proven in isolated tests; production unqualified |
| Ownership and privacy | No required third-party relay; verified per-topic isolation and owner-controlled recoverable keys | Optional snapshot encryption; topic-local history in this change; upgrade migration and shared resource isolation remain |
| Native experiences | Android and Linux build, install, accessible controls and lifecycle tests | Android debug build; Linux pending |
| Reliability | Restart replay, retention gaps, bounded retries, load and recovery tests | Basic restart/replay and restore tested; sustained delivery unqualified |
| Interoperability | Documented API and CLI; migration fixture with duplicate/loss checks | Independent API and CLI present; ntfy migration pending |
| Security | Verified scoped access, secure sessions, TLS and permission boundaries | Scoped bearer access; account sessions merged; HTTPS deployment pending |

No superiority or feature parity claim. Evaluate upstream alternatives and licensing using current evidence before comparison or migration.

Owner-controlled offline re-encryption and replay tests advance recovery objectives; no automatic rotation claim.

Loss-refusing internal snapshot migration advances recovery objectives; ntfy migration remains distinct.

Native multi-topic inbox supports explicit scope and bounded retrieval; no background delivery claim.

Owner-controlled opt-in device credential storage advances privacy goals; no permanent password login claim.
