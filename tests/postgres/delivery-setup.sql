-- Disposable fixture only, after 004: consent for the synthetic adapter streams.
INSERT INTO notify_access.delivery_consent(tenant,recipient,publisher,topic,enabled,allow_since)
SELECT t,'00000000-0000-0000-0000-000000000101','00000000-0000-0000-0000-000000000102','alerts/security',true,'2000-01-01Z'
FROM (VALUES ('00000000-0000-0000-0000-000000000100'::uuid),('00000000-0000-0000-0000-000000000777')) v(t);
