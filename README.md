# GoreeCloud Notify

**Every important event. One trusted place.**

Independent, self-hosted notification infrastructure for personal and family cloud use. No paywalls, ads or owner infrastructure defaults. Clean-slate Rebranded Import using selected Notifo backend components; no upstream UI.

## Development foundation

This initial slice imports Notifo topic parsing and channel preference merge semantics, with original canonical topic validation, exact/hierarchical matching, fail-closed pure delivery policy evaluation and a local CLI. The CLI does not send notifications. No running service, authentication provider, persistence, network delivery or MIPS qualification is claimed.

Requires .NET 10. No NuGet packages are needed by this slice.

```sh
dotnet run --project tests/Notify.Tests
dotnet run --project src/Notify.Cli -- match security security/alerts --descendants
```

The policy evaluator accepts synthetic authorization/consent inputs; these are NOT trusted API authentication. An eventual service must derive them from verified server-side identity and consent. See [features](docs/FEATURES.md), [objectives](docs/OBJECTIVES.md), [roadmap](docs/ROADMAP.md), [architecture](docs/ARCHITECTURE.md), [imports](docs/IMPORTS.md) and [security](SECURITY.md).

MIT for original source; imported files retain upstream MIT notices. See licenses/Notifo-MIT.txt and docs/IMPORTS.md.
