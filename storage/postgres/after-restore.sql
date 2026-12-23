-- Run once, as the database administrator, after restoring an older copy and before starting Notify.
-- See docs/BACKUP.md. Not a migration.
--
-- Phones remember the number of the last alert they read. An older copy would give the same numbers
-- out again, and phones that are already past them would never see those alerts. Skip far ahead.
BEGIN;
UPDATE notify.stream SET last_seq = last_seq + 1000000;
SELECT count(*) AS inboxes, (SELECT max(created_at) FROM notify.event) AS newest_alert_in_this_copy FROM notify.stream;
COMMIT;
