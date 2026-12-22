# Deleting notifications

Recipients can permanently delete their own notifications. Migration 009 follows 001–008.

## Rules

- **Deletion is permanent.** There is no undo or trash. A client must ask before deleting, or offer its own short undo before it sends the request.
- **It also stops delivery.** Pending delivery is cancelled in any state, even when a worker already holds the event. Content already handed to a worker or device cannot be recalled, but it is never sent again: the worker finds no delivery to record or retry.
- **A publisher retry does not bring it back.** The publisher gets the normal answer for a repeated request and is not told about the deletion. Because the original is gone, a changed request under the same key gets that answer too, instead of a conflict.
- **Only the recipient's own events.** Unknown, already deleted and other people's IDs are ignored, so repeating a request is safe. The answer counts actual deletions.
- **Sequence numbers are never reused.** Replay skips the gap and existing cursors keep working.

## Who can delete

Deleting needs `delete_events` on the recipient's `read_grant`. It defaults to false, and existing inbox readers and consent managers do not gain it. The REST module uses a separate `DeleteEvents` operation with its own database login.

## What remains

- **A deletion record** in `notify.deleted_event`: tenant, recipient, publisher, event ID, sequence number, time and a SHA-256 hash of the publisher's idempotency key. It holds no topic or content. Its purpose is to recognise retries. A predictable key could be guessed from its hash. They can be removed after 90 days (RETENTION.md).
- **Backups and database files.** Deleted content stays in backups until they expire, and in database files until PostgreSQL reclaims the space. Clients should tell people this.
- **Consent and its history** are unchanged.

## REST API

`POST /v1/notifications/delete` with exactly `{"eventIds": ["<uuid>", ...]}`, 1 to 100 IDs. Returns `{"deleted": n}`. Authentication, body limits and errors match [API.md](API.md).

## Upgrade and reversal

009 deletes nothing and changes no existing event, outbox or consent row. It replaces the internal `notify.publish` with the same contract plus the retry check, and gives the non-login owner role permission to delete events and outbox rows. After upgrading, set `delete_events` for the logins that should have it.

To reverse, drop `notify_access.delete_events`, revoke those permissions and restore `notify.publish` from 001. Dropping the deletion records as well would let late publisher retries recreate deleted notifications. No reversal has been tested.

## Not included

Deleting everything at once, automatic deletion, export before deletion, and removing a person's data when they leave.
