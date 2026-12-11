-- Sample recipes (docs/accounts-simplification.md §3): a new household gets the recipes of the current sample pack.
-- The marker is the only way the server recognizes them (never title or content, the pack changes): they stay
-- outside the recipe limit, also after editing.
ALTER TABLE recipe ADD COLUMN sample_pack text;
