# Changelogs

No official Stable release has been published.

## Development baseline — verified December 3, 2026

- PRs 1–6: independent Go service, exact topic grants, durable replay, bounded long polling, native CLI, restricted Compose preparation, bounded publish idempotency and CLI wait.
- PR 7: native Android development preview, foreground-session clearing, dedicated Android build/test CI and debug APK artifact.
- PR 8: authenticated topic-grant discovery.
- PR 9: explicit CLI idempotency keys.
- PR 10: optional authenticated encrypted snapshots and isolated restored-copy test.
- Main evidence: 20d131c. Encryption mode mismatch rejects existing plaintext; no automatic migration.
- PR 11: local account sessions in review; not included in this verified baseline. Android account interface also remains development work until separately merged and qualified.

- Development change: stopped-source encrypted key rotation into a new verified private copy; no live cutover.
