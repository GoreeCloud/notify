# Record retention

Finished delivery records, old consent history and deletion records can be removed after fixed periods. Migration 011 follows 001–009. Number 010 is reserved for device endpoints, which this does not depend on.

**Nothing runs automatically.** An operator must grant the permission and schedule the calls.

## Periods

| Record | Removed after |
| --- | --- |
| Delivered and expired delivery records | 30 days from finishing |
| Failed delivery records | 90 days from finishing |
| Consent history | 2 years, always keeping the latest entry for each recipient, publisher and topic |
| Deletion records | 90 days from deletion |

**Inbox notifications are never removed by this.** Only their recipient can delete them (DELETION.md). Notifications still waiting for delivery are not touched either.

The periods are written into the database function, so no caller can pass a wrong number and lose records. Changing one needs a new reviewed migration.

## Running it

1. Take a backup and verify that it restores.
2. Give one dedicated worker login `purge` on its `worker_grant`. It defaults to false, and delivery workers do not gain it.
3. Call `CountDueRecordsAsync` and review the counts. It removes nothing.
4. Call `RemoveDueRecordsAsync` with a limit of 1 to 1,000, and repeat until every count is below the limit.

Both return counts only, never content. Removal is permanent. Cleanup skips records in use, so delivery, publishing and recipients do not wait for it. Two cleanups for the same tenant run one after the other.

## Effects

- After a delivery record is removed, the notification stays in the inbox and can still be deleted. How its delivery ended is no longer known.
- A publisher retry still gets the original answer and is not delivered again.
- After a deletion record is removed, a publisher that retries the same request more than 90 days later would create the notification again.
- Backups keep removed records until they expire.

## Upgrade and reversal

011 removes nothing. It adds a finish time to delivery records, set by a trigger for every path that ends a delivery. Records already finished start counting from the migration, so none is removed early. The migration locks the outbox while it fills in that column.

To reverse, drop `purge_records` and revoke DELETE on the two record tables from the owner role. The finish time can stay. Removed records can only come from a backup. No reversal has been tested.

## Not included

A scheduler, automatic inbox deletion, and removing a person's data when they leave.
