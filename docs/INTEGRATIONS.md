# Integrations

| System | Current state | Boundary |
| --- | --- | --- |
| GoreeCloud UI | Pinned Android Material 3 Expressive source adapter from gc-ui commit 605bfb29ae6c83ecc75896b0abcda330fe193401 | MIT source notice retained; no claim of full platform or device acceptance |
| GoreeCloud Identity | Pending | Merged local password preview (PR 11) is not Identity integration |
| GoreeShield | Pending | Encrypted history and session clearing are local controls, not an integrated policy engine |
| Wardveil | Pending | No external threat detection, telemetry or policy integration claimed |
| GoreeCloud Mesh | Pending | No verified orchestration or cross-product data exchange |
| ntfy | Separate product | Optional migration/compatibility only; no runtime dependency |
| Docker Compose | Development configuration only | Host networking and loopback; production isolation pending |
| OpenCloud | Governing document authority | Not a runtime notification store or backup integration |
| GitHub Actions | Go and Android build/test workflows | Pinned actions; debug builds only, no production signing |
| Standard libraries / Android dependencies | Go standard library; Compose and AndroidX via pinned Gradle dependencies | Review dependency licenses and source before distribution |

Root source license Apache-2.0; vendored UI source retains separate MIT license in android/gc-ui-compose/LICENSE. Full dependency/license inventory and release clearance remain acceptance work. Never include tokens, passwords or storage keys in documentation.

Key rotation uses the Go standard library and an offline local copy; no external key manager integration.

Offline migration uses the Go standard library; no external store or identity integration.

Android topic discovery uses independent Notify API and existing pinned GoreeCloud UI; no new dependencies.

Android platform Keystore and authenticated local encryption protect the remembered scoped connection. No Vault or Identity integration claimed.
