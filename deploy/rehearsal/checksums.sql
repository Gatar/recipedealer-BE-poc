-- Checksums of the household data a migration of the accounts must not change (docs/accounts-simplification.md §11):
-- run before and after; the output must be identical. Prints only counts and MD5 sums, never content.
--   psql -qAt -v ON_ERROR_STOP=1 -f checksums.sql
--
-- Part 1, whole tables: every row of the recipe, capture and photo tables (HouseholdMigrationTest.UNTOUCHED without
-- the tables a running worker changes: capture_state, processing_run, web_image, ai_ledger, recipe_lock). For the
-- dress rehearsal (worker off).
-- Part 2, the default household as the spec lists it: recipes (id, head, updated_at, deleted_at), revisions (id,
-- content), keys, tags, captures (id, body_sha256), files. For the check right after the promotion, while the worker
-- runs.

SELECT 'table ' || t.name || '|' || c.rows || '|' || c.sum
FROM (VALUES ('recipe'), ('recipe_key'), ('recipe_revision'), ('recipe_tag'), ('tag'), ('tag_category'), ('capture'),
             ('capture_attachment'), ('capture_resolution'), ('user_photo'), ('dish_photo'), ('pdf_image'),
             ('blob')) AS t(name)
CROSS JOIN LATERAL (
    SELECT (xpath('/row/rows/text()', x))[1]::text AS rows, (xpath('/row/sum/text()', x))[1]::text AS sum
    FROM query_to_xml(format(
        'SELECT count(*) AS rows, md5(coalesce(string_agg(r::text, ''|'' ORDER BY r::text), '''')) AS sum FROM %I r',
        t.name), false, true, '') AS x
) c
ORDER BY t.name;

WITH h AS (SELECT '00000000-0000-7000-8000-000000000001'::uuid AS id)
SELECT 'default ' || part || '|' || rows || '|' || sum
FROM (
    SELECT 'recipes' AS part, count(*) AS rows,
           md5(coalesce(string_agg(concat_ws(',', id, head_revision_id, updated_at, deleted_at, merged_into, purged_at),
                                   '|' ORDER BY id), '')) AS sum
    FROM recipe WHERE household_id = (SELECT id FROM h)
    UNION ALL
    SELECT 'revisions', count(*), md5(coalesce(string_agg(concat_ws(',', v.id, v.content_hash, md5(v.content::text)),
                                                          '|' ORDER BY v.id), ''))
    FROM recipe_revision v JOIN recipe r ON r.id = v.recipe_id WHERE r.household_id = (SELECT id FROM h)
    UNION ALL
    SELECT 'keys', count(*), md5(coalesce(string_agg(concat_ws(',', kind, value, recipe_id, capture_id),
                                                     '|' ORDER BY kind, value, recipe_id), ''))
    FROM recipe_key WHERE household_id = (SELECT id FROM h)
    UNION ALL
    SELECT 'tags', count(*), md5(coalesce(string_agg(x, '|' ORDER BY x), ''))
    FROM (SELECT concat_ws(',', 'c', name, title, position) AS x FROM tag_category WHERE household_id = (SELECT id FROM h)
          UNION ALL SELECT concat_ws(',', 't', category, name, title, position) FROM tag WHERE household_id = (SELECT id FROM h)
          UNION ALL SELECT concat_ws(',', 'r', recipe_id, category, tag) FROM recipe_tag WHERE household_id = (SELECT id FROM h)) t
    UNION ALL
    SELECT 'captures', count(*), md5(coalesce(string_agg(concat_ws(',', id, body_sha256), '|' ORDER BY id), ''))
    FROM capture WHERE household_id = (SELECT id FROM h)
    UNION ALL
    SELECT 'files', count(*), md5(coalesce(string_agg(sha, '|' ORDER BY sha), ''))
    FROM (SELECT a.blob_sha256 AS sha FROM capture_attachment a JOIN capture c ON c.id = a.capture_id
          WHERE c.household_id = (SELECT id FROM h)
          UNION SELECT blob_sha256 FROM user_photo WHERE household_id = (SELECT id FROM h)
          UNION SELECT d.blob_sha256 FROM dish_photo d JOIN capture c ON c.id = d.capture_id
          WHERE c.household_id = (SELECT id FROM h)
          UNION SELECT p.blob_sha256 FROM pdf_image p JOIN capture c ON c.id = p.capture_id
          WHERE c.household_id = (SELECT id FROM h) AND p.blob_sha256 IS NOT NULL
          UNION SELECT thumbnail_blob FROM recipe WHERE household_id = (SELECT id FROM h) AND thumbnail_blob IS NOT NULL) f
) s
ORDER BY part;
