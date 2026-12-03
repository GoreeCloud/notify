# Encrypted history preview

Optional owner-held 256-bit random key in a private regular file (mode 0600, 64 lowercase hex characters). Start notifyd with -storage-key-file /private/path. Keep the key outside the repository and data directory; never expose it in command arguments, logs, or backups stored alongside the ciphertext. Generate with an approved cryptographic random source, retain a separate protected recovery copy. Existing plaintext state is refused in encrypted mode; encrypted state is refused without the key. No automatic migration or downgrade. Start with a new empty data directory.

The complete notification snapshot is protected using AES-256-GCM with a fresh random nonce per write, authenticated format header, and the existing fsynced atomic replacement. Incorrect keys, corrupted ciphertext and format mismatch fail closed. This protects retained file contents, not memory, filesystem metadata, access patterns, host compromise or rollback of an older valid snapshot. It does not provide end-to-end encryption, key rotation or secure deletion. Credential hashes and configuration are separate.

Recovery rehearsal: stop an isolated preview, copy its snapshot to a new private directory, provision the separately held key and approved config, start on a different loopback port, verify history/cursors and access grants. Never overwrite live data during a rehearsal. Losing the key loses access. Plaintext historical copies are not retroactively protected. No production migration is authorized.

## Offline key rotation rehearsal

Stop the preview server first. Prepare two distinct owner-only key files, with the new random key backed up separately. Run:

    notifyd rotate-key-copy -source /private/source -destination /private/new-copy -config /private/config.json -old-key-file /private/old.key -new-key-file /private/new.key

The destination must not exist. This creates and verifies an encrypted copy under the new key, preserving the original snapshot. An active source lock, wrong old key, same key or existing destination is rejected. Failure may leave an incomplete destination; never use it without verification. Rehearse access and replay on an isolated loopback instance before any deployment decision. This does not rotate production keys, change configuration, securely erase old data, or manage backup schedules. Keep both keys and their matching backup sets until the recovery policy authorizes retirement.
