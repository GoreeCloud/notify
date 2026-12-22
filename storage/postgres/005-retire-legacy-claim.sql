-- Original GoreeCloud MIT source. Transactional migration after 001-004.
-- The identifier-only claim from 002 ignores delivery consent: a worker could spend all
-- five attempts on events the recipient never consented to and leave them permanently dead.
-- notify_access.claim_delivery (004) is the only remaining runtime claim path.
-- Stop workers that still call the old function first. No event or outbox row is changed;
-- leases already held stay valid for notify_access.finish and normal expiry.
BEGIN;
-- No CASCADE: an unexpected dependent object must block the migration for review.
DROP FUNCTION notify_access.claim(uuid,integer);
-- The definer owner no longer needs the raw claim, so no wrapper can reach it by mistake.
REVOKE EXECUTE ON FUNCTION notify.claim(uuid,integer) FROM notify_access_owner;
COMMIT;
