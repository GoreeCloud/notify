# GoreeCloud Notify

GoreeCloud Notify is an early-stage native, open-source, privacy-first, self-hosted notification platform intended to replace ntfy once independently qualified as stable.

**Status: Early Alpha. Independent Go server and CLI, native Android debug preview, optional encrypted history and local account sessions. Production and physical-device qualification remain pending.**

## Project separation

- [GoreeCloud/ntfy](https://github.com/GoreeCloud/ntfy) maintains the existing ntfy-dependent native front-ends and enhancements.
- This repository owns the independent first-party Notify platform, including its own notification server and native clients. It is not merely a front-end for ntfy. Compatibility and migration tooling may be developed without making ntfy a required runtime dependency.

## Proposed development priorities

- Secure self-hosted publish/subscribe service, durable message delivery, topic permissions, and scoped authentication.
- Native Android and Linux experiences using GoreeCloud UI, with accessible notification controls and offline/reconnect behavior.
- GoreeCloud Identity, GoreeCloud Mesh, GoreeShield, and Wardveil integration under verified contracts; no integration is claimed yet.
- Documented API, interoperability and migration tooling, backups and tested restore, automated tests, and reproducible releases.

## Production transition

Keep the existing ntfy deployment operational until security, reliability, device acceptance, migration, recovery and rollback gates pass. No production cutover is authorized by repository creation alone. Do not rely on this project for emergency notifications.

## License

Apache-2.0. See [LICENSE](LICENSE). The vendored GoreeCloud UI adapter retains its separate [MIT license](android/gc-ui-compose/LICENSE). Dependency/license inventory is required before release.

## Run the independent server locally

Linux with Go 1.26+ (development preview only). No ntfy service or third-party Go modules are required.

    go test -race ./...
    go build -o notifyd ./cmd/notifyd
    ./notifyd generate-token

Generate a separate token for each client, keep its value private, and put only the resulting digest into an owner-only configuration file outside source control. Example configuration (replace the placeholder with the generated digest):

    {"credentials":[{"sha256":"<64 lowercase hex digest>","read":["family"],"write":["family"]}]}

Set file permissions to 0600 and start on loopback:

    ./notifyd -config /path/to/private/config.json -data ./data

The initial API supports authenticated topic publishing, cursor-based polling, persistent topic-local bounded history, priority, and exact read/write grants. See [the API and security limitations](docs/api.md). The native Android debug preview is documented in [android/README.md](android/README.md). Optional encrypted storage is documented in [docs/encryption.md](docs/encryption.md). No production deployment or native client acceptance is claimed.

## Project records

- [Changelogs](docs/CHANGELOGS.md)
- [Implemented features](docs/IMPLEMENTED%20FEATURES.md)
- [Planned features](docs/PLANNED%20FEATURES.md)
- [Roadmap](docs/ROADMAP.md)
- [Competitive objectives](docs/COMPETITIVE-OBJECTIVES.md)
- [Integrations](docs/INTEGRATIONS.md)

Storage format v2 isolates topic cursors and retention. Existing v1 snapshots are refused without modification; explicit migration is required. See docs/api.md.

Encrypted history supports an offline key-rotation copy rehearsal; see [encryption](docs/encryption.md).

Offline v1 copy migration preserves retained events and idempotency mapping or refuses over-capacity input; client cursor reset required. See [migration](docs/migration.md).

Native Android foreground preview supports explicit multi-topic subscriptions (1–4) and permission-aware publishing. See [Android](android/README.md).

Android opt-in remembered connections use platform Keystore encryption; see [Android](android/README.md).
