# GoreeCloud Notify

GoreeCloud Notify is a planned native, open-source, privacy-first, self-hosted notification platform intended to replace ntfy once independently qualified as stable.

**Status: repository initialized; implementation and production qualification are pending.**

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

Apache-2.0. See [LICENSE](LICENSE).
