# Checking sign-in

`src/Notify.Identity` checks the access tokens that people's apps and services send to Notify. It follows GoreeCloud Identity's [access-token profile](https://github.com/GoreeCloud/identity/blob/main/docs/SERVICE-ACCESS-TOKENS.md). It is a development module. There is no host, approved issuer, client, credential or deployment yet.

## Permissions

The founder approved these on 2026-12-22.

| Permission | Who | Opens |
| --- | --- | --- |
| `notify.events.publish` | Services | Publish |
| `notify.inbox.read` | People | Read the inbox |
| `notify.inbox.delete` | People | Delete from the inbox |
| `notify.consents.manage` | People | List and change consent, and set quiet hours |
| `notify.devices.use` | People | Register, remove, confirm and stream on a device |

A permission only allows asking. The stream grant and the database still decide which stream the caller may use. The permission rule is part of every endpoint (`NotifyPermissions`), so a host cannot leave it out.

## What is checked

- One signed token in the `Authorization` header: `at+jwt`, RS256, at most 8192 bytes, issued by the one configured issuer for `notify-api` alone.
- A lifetime of at most 300 seconds, with five seconds of clock tolerance.
- A client from the configured list, used by the kind of caller it is listed for. A person's token has a sign-in time and a service's token does not.
- No key-bound or delegated tokens. The profile does not define their extra checks yet.
- **Identity is asked about every token**, because every Notify operation writes or shows personal data. A sign-out or a revoked token therefore takes effect on the next call. A token that already failed is never sent to Identity.

If Identity cannot answer, the call is refused with 503. Signing keys are kept for at most five minutes and are not used after that, also not during an outage. A made-up key ID causes at most one key download every 30 seconds.

| Answer | Meaning |
| --- | --- |
| 401 `unauthorized` | No valid token. Get a new one. |
| 403 `insufficient_scope` | The token lacks the permission, or belongs to the wrong kind of caller. |
| 403 `forbidden` | The permission is there, but not a grant for this stream. |
| 429 `rate_limited` | Too many calls. See [OPERATIONS.md](OPERATIONS.md). |
| 503 `unavailable` | Identity did not answer. Wait and try again. |

The log names the reason for a refusal. It never holds a token or a secret. `AddNotifyIdentity` also turns off ASP.NET Core's request log (`Microsoft.AspNetCore.Hosting.Diagnostics`), because it writes full addresses, and a client could wrongly put its token in one. A host or proxy with its own request log must leave out the query part.

## How an app finds Identity

`MapNotifySignInMetadata` publishes `/.well-known/oauth-protected-resource` ([RFC 9728](https://www.rfc-editor.org/rfc/rfc9728)): this server's address, its one issuer and the permissions above. People then only type the Notify address. It is open to everyone and holds nothing personal. The [Android app](ANDROID.md) uses it.

## Host setup

1. Call `AccessTokenVerifier.ConnectAsync` with the issuer, the `notify-api` secret and the caller list. None has a default. Supply the secret from a secret store.
2. Pass the result to `AddNotifyIdentity`, and `AccessTokenAuthentication.Scheme` to `IssuerStreamAuthorizer`.
3. Call `MapNotifySignInMetadata` with the address that people type and the same issuer.
4. Dispose the verifier after the host stops.

## Limits

- An open alert stream is checked when it opens. After a sign-out it can stay open until its token expires, which is at most five minutes.
- Asking Identity for every call makes Notify depend on Identity being up.
- Exchanged tokens from another service (Identity's "intermediary" callers) are refused.
- Changing the `notify-api` secret needs a new verifier. The production host is not built. Limits are in [OPERATIONS.md](OPERATIONS.md).

## Tests

`tests/postgres/run-adapter.sh` runs all of these:

- `IdentityFixture`: every refusal above, outages, key rotation and unusable configuration, against an in-memory issuer with throwaway keys.
- `IdentityApiFixture`: the real handler, permission rule, endpoints and database together, for each operation.

`EngineCheck` is a small test program that lets Identity's own fixture run this check against its real engine. It accepts only that fixture's loopback address.

## Dependencies

`Microsoft.IdentityModel.JsonWebTokens` 8.25.0 and its Tokens, Logging and Abstractions packages (MIT, commit `44b2b1630e33e02a9f180015fcb0e8eef386babe`) do all signature work. They ask for `Microsoft.Bcl.Cryptography` 10.0.2, which has the high-severity CVE-2026-128145, so 10.0.16 is pinned instead. Exact hashes are in the lock files. The test run verifies package signatures and fails on any known advisory. Only `Notify.Identity` uses these packages.
