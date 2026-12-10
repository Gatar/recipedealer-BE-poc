-- Working devices and their token hashes before the accounts migration (schema up to V27: app_user).
SELECT 'live devices|' || count(*) || '|' || md5(coalesce(string_agg(encode(d.token_hash, 'hex'), ',' ORDER BY d.id), ''))
FROM device_token d JOIN app_user u ON u.id = d.user_id JOIN household h ON h.id = u.household_id
WHERE d.revoked_at IS NULL AND u.deleted_at IS NULL AND h.deleted_at IS NULL;

SELECT 'live households|' || count(*) FROM household WHERE deleted_at IS NULL;

SELECT 'live owners|' || count(*) FROM app_user WHERE role = 'owner' AND deleted_at IS NULL;
