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

## Topic-local history development change

- PR 11: password sessions merged; PR 12: Android account login merged; PR 13: six required repository records merged.
- This change: storage format v2, 64 retained events per topic, 16 total configured/retained topics, per-topic IDs, idempotency and wake channels. Legacy v1 data refused unchanged; explicit copy migration and client cursor reset required before upgrade. No release or production cutover.

- Development change: stopped-source encrypted key rotation into a new verified private copy; no live cutover.

- Development change: explicit loss-refusing v1-to-v2 copy migration with source lock and reopen validation.

- Android development change: explicit multi-topic foreground subscriptions, topic-scoped cursor and inbox keys, permission-aware publishing.

- Android development change: opt-in Keystore-encrypted saved connection, explicit load/forget; no password persistence.
