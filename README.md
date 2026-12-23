# GoreeCloud Notify

**Every important event. One trusted place.**

Independent, self-hosted notification infrastructure for personal and family cloud use. No paywalls, ads or owner infrastructure defaults. Clean-slate Rebranded Import using selected Notifo backend components; no upstream UI.

## Development foundation

This initial slice imports Notifo topic parsing and channel preference merge semantics, with original canonical topic validation, exact/hierarchical matching, fail-closed pure delivery policy evaluation and a local CLI. The CLI does not send notifications. An internal PostgreSQL persistence/outbox foundation is also implemented and locally tested; no running service, authentication provider, application-level DB adapter, network delivery or MIPS qualification is claimed.

Requires .NET 10. No NuGet packages are needed by this slice.

```sh
dotnet run --project tests/Notify.Tests
dotnet run --project src/Notify.Cli -- match security security/alerts --descendants
```

The policy evaluator accepts synthetic authorization/consent inputs; these are NOT trusted API authentication. An eventual service must derive them from verified server-side identity and consent. See [features](docs/FEATURES.md), [objectives](docs/OBJECTIVES.md), [roadmap](docs/ROADMAP.md), [architecture](docs/ARCHITECTURE.md), [imports](docs/IMPORTS.md) and [security](SECURITY.md).

Run the isolated PostgreSQL fixture with Docker using `bash tests/postgres/run.sh`. See [persistence design and acceptance](docs/PERSISTENCE.md) for scope and failure semantics.

MIT for original source; imported files retain upstream MIT notices. See licenses/Notifo-MIT.txt and docs/IMPORTS.md.

The [scoped database access foundation](docs/ACCESS.md) separates publisher, recipient and worker capabilities using explicit grants bound to authenticated PostgreSQL sessions. This is an internal database contract, not a public authentication API or a live service.

The [.NET PostgreSQL adapter](docs/ADAPTER.md) connects the internal scoped access functions with typed parameters, bounded inputs and sanitized failures. Run the isolated integration fixture with Docker: bash tests/postgres/run-adapter.sh. It uses exact locked NuGet dependencies only for the adapter, and no real notification service or credentials.

The secure connection factory enforces explicit operator-owned database configuration, verified TLS, SCRAM channel binding and restricted role admission. See [adapter contract](docs/ADAPTER.md). The fixture's certificates and credentials are disposable test data, not deployment defaults.

The [REST API v1 development module](docs/API.md) implements publication and scoped cursor replay using ASP.NET Core and the secure storage adapter. It has no production executable host or default authentication; actual Identity integration remains an activation gate.

The [consent-gated delivery foundation](docs/DELIVERY.md) adds opt-in worker claim and payload preparation to the durable outbox. [Delivery to connected devices](docs/CONNECTED-DELIVERY.md) adds a sender for the recipient's own devices, with [registration, stream and confirmation endpoints](docs/DEVICES.md). An [Android app](docs/ANDROID.md) that uses them is in development. There is no host or outside push provider yet. [Recipient consent management](docs/CONSENT.md) lets authorized recipients grant and revoke delivery per named publisher and topic.
