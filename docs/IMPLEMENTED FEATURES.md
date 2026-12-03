# Implemented features

Verified main baseline: 20d131c (December 3, 2026). Early Alpha.

| Component | Implemented | Evidence / limits |
| --- | --- | --- |
| Server | Go HTTP API, exact credential topic grants, health, publish and replay | PRs 1, 2, 5, 8; no external ntfy runtime |
| Delivery | Bounded long polling, cursor expiry, durable retained events | Global cursors and retention reveal aggregate activity; no background delivery |
| Retry | Bounded idempotency, CLI explicit key | PRs 5, 9; no unbounded exactly-once guarantee |
| Storage | Optional AES-256-GCM encrypted snapshot | PR 10, wrong-key/tamper and isolated restore tests; no key rotation or plaintext migration |
| CLI | Publish, read, live wait, protected token file | PRs 3, 6, 9 |
| Android | Native Kotlin/Compose, token login, session inbox/publish, foreground clearing | PR 7, compiled debug APK and unit tests; physical device and HTTPS acceptance pending |
| Packaging | Nonroot restricted Compose preview | PR 4; runtime and production isolation unqualified |

Source references: [API](api.md), [CLI](cli.md), [encryption](encryption.md), [Android](../android/README.md). No production deployment or replacement of ntfy.

Offline key rotation copy: local tests verify re-encryption, old-key rejection, preserved source, source lock and replay. See encryption.md.
