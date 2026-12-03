# Implemented features

Verified preceding main baseline: 553df29 (December 3, 2026). Early Alpha; topic history change qualified by local tests in this PR.

| Component | Implemented | Evidence / limits |
| --- | --- | --- |
| Server | Go HTTP API, exact credential topic grants, health, publish and replay | PRs 1, 2, 5, 8; no external ntfy runtime |
| Delivery | Bounded long polling, cursor expiry, durable retained events | Topic-local cursor/retention and wake signals; no background delivery; shared resource timing remains |
| Retry | Bounded idempotency, CLI explicit key | PRs 5, 9; no unbounded exactly-once guarantee |
| Storage | Optional AES-256-GCM encrypted snapshot | PR 10, wrong-key/tamper and isolated restore tests; no key rotation or plaintext migration |
| CLI | Publish, read, live wait, protected token file | PRs 3, 6, 9 |
| Android | Native Kotlin/Compose, token login, session inbox/publish, foreground clearing | PRs 7, 12; HTTPS account login and token mode; compiled debug APK and unit tests; physical device and HTTPS acceptance pending |
| Packaging | Nonroot restricted Compose preview | PR 4; runtime and production isolation unqualified |

Source references: [API](api.md), [CLI](cli.md), [encryption](encryption.md), [Android](../android/README.md). No production deployment or replacement of ntfy.

Local password sessions (PR 11) use salted verifiers, 30-minute expiry, scoped grants and revocation. No production Identity integration. Topic storage v2 changes ID semantics and rejects v1 files.

Offline key rotation copy: local tests verify re-encryption, old-key rejection, preserved source, source lock and replay. See encryption.md.

Legacy storage migration: synthetic plaintext/encrypted copy and overflow refusal tests passed; production upgrade not qualified.

Android multi-topic foreground preview: local APK build and unit tests; real HTTPS/device and reconnect qualification remain.

Android scoped-token vault preview: local JVM authenticated-codec tests and APK build; physical Keystore acceptance pending.
