-- Working devices after the accounts migration (V28: person) and the consistency checks of §11 (dress rehearsal,
-- point 3). "live devices" must equal the line of devices-before.sql; every check line must end in 0.
SELECT 'live devices|' || count(*) || '|' || md5(coalesce(string_agg(encode(d.token_hash, 'hex'), ',' ORDER BY d.id), ''))
FROM device_token d JOIN person p ON p.id = d.user_id JOIN household h ON h.id = p.household_id
WHERE d.revoked_at IS NULL AND p.deleted_at IS NULL AND h.deleted_at IS NULL;

SELECT 'live households|' || count(*) FROM household WHERE deleted_at IS NULL;

SELECT 'live owners|' || count(*) FROM person WHERE former_owner AND deleted_at IS NULL;

SELECT 'check: working devices without a live person|' || count(*)
FROM device_token d LEFT JOIN person p ON p.id = d.user_id AND p.deleted_at IS NULL
WHERE d.revoked_at IS NULL AND p.id IS NULL;

SELECT 'check: persons without a household|' || count(*)
FROM person p LEFT JOIN household h ON h.id = p.household_id WHERE h.id IS NULL;

SELECT 'check: households with an owner|' || count(*) FROM household WHERE owner_person_id IS NOT NULL;

-- a live household with persons but without a former owner could never get an owner (claim-owner)
SELECT 'check: live households nobody can claim|' || count(*)
FROM household h
WHERE h.deleted_at IS NULL
  AND EXISTS (SELECT 1 FROM person p WHERE p.household_id = h.id AND p.deleted_at IS NULL)
  AND NOT EXISTS (SELECT 1 FROM person p WHERE p.household_id = h.id AND p.deleted_at IS NULL AND p.former_owner);

SELECT 'check: login rows|' || (SELECT count(*) FROM login_identity) + (SELECT count(*) FROM pairing_code);
