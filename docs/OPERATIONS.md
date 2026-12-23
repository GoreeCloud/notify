# Limits and access changes

Two parts of `src/Notify.Api` for running Notify safely. The [server](SERVER.md) uses both. There is no deployment yet.

## Limits

Every endpoint applies these. A host that sets nothing gets the defaults, which suit a family. They stop a runaway app, not ordinary use.

| What | At once after a quiet period | Then, each second |
| --- | --- | --- |
| Publish, for each service | 60 | 2 |
| Read the inbox, for each person | 60 | 2 |
| Delete, for each person | 30 | 1 |
| Consent, for each person | 30 | 1 |
| Devices, for each person | 200 | 20 |
| Questions to Identity, for each caller | 400 | 40 |

Devices have more room because every device confirms every alert.

- One caller can have 16 calls running, and all callers together 64. Identity gets at most 64 questions at the same time.
- An open alert stream does not count as a running call. `DeviceHub` limits those: eight devices for each person and 1,024 in total.
- Only a token with a valid signature has a budget, so forged tokens cannot use up someone else's.

| Answer | Meaning |
| --- | --- |
| 429 `rate_limited` | This caller is too fast. Wait for the seconds in `Retry-After`. |
| 503 `unavailable` | Notify as a whole is full. Wait and try again. |

A publisher that gets 429 can repeat the same request with the same key. Register one `NotifyLimits` to change the call limits, and set `CallerChecks` and `MaxConcurrentChecks` in `AccessTokenOptions` for Identity.

Limits are counted in one process. Two copies of Notify would each allow the full amount.

## Changing who has access

`LiveStreamAuthorizer` makes the same decisions as `IssuerStreamAuthorizer`, but its list can change without a restart. Use it to add or remove a person or service, or to give a database login a new password.

1. To remove access, revoke the grant **in the database first**. That is what counts. The list in Notify only decides what this process hands out.
2. Open storage for each new or changed grant with `SecureConnection.OpenAdmittedAsync`.
3. Call `ReplaceAsync` with the complete new list. Reuse the same grant and storage for everyone who does not change.

What happens then:

- New calls use the new list at once.
- People who did not change notice nothing. Their streams stay open.
- For a removed or changed grant, open streams end at once, running calls finish, and its database connections close. After 30 seconds they close even if a call is stuck.
- A list with a mistake is rejected as a whole and changes nothing. An empty list, one login used twice, and storage that moves to another person all count as mistakes.

The class owns the storage of the grants it accepted. After a rejected list, the caller still has to close the storage it opened for it.

## Still needed in a host

- Limits here start after a request has arrived. The server also limits connections, header sizes and slow requests. A proxy in front needs its own.
- A reviewed way to change the list of grants, and a record of each change.
- Load tests on the real computer. The numbers above are careful starting points, not measured capacity.

## Tests

`OperationsFixture` runs over HTTP with the real test database: each limit, callers that hang up, removal, a new credential during a running call, rejected lists, and calls that keep running while access changes 25 times. `IdentityFixture` covers the limits on questions to Identity. Run `bash tests/postgres/run-adapter.sh`.
