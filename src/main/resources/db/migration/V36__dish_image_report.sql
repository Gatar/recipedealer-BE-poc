-- Reports of a default dish image (AI sketch) from the app: Google Play's AI-generated content policy asks for a way
-- to report offensive AI content without leaving the app (../docs/play-store-app.md §2 in the meta-repo). A report
-- never changes the image by itself: the admin looks at it in the dashboard and marks it resolved, regenerates or
-- blocks the key. Household data (the comment): deleted with the household's purge, resolved ones after 90 days.
CREATE TABLE dish_image_report (
    id           uuid PRIMARY KEY,
    dish_key     text        NOT NULL,
    -- the image the reporter saw (a regenerated key has another one)
    blob_sha256  char(64),
    household_id uuid        NOT NULL REFERENCES household (id),
    device_id    uuid        NOT NULL REFERENCES device_token (id) ON DELETE CASCADE,
    -- cleared by the recipe's purge (the recipe row stays as a tombstone)
    recipe_id    uuid REFERENCES recipe (id),
    comment      text CHECK (length(comment) <= 500),
    created_at   timestamptz NOT NULL DEFAULT now(),
    resolved_at  timestamptz
);
-- one open report of a key per device
CREATE UNIQUE INDEX dish_image_report_open_idx ON dish_image_report (device_id, dish_key) WHERE resolved_at IS NULL;
CREATE INDEX dish_image_report_key_idx ON dish_image_report (dish_key) WHERE resolved_at IS NULL;
CREATE INDEX dish_image_report_household_idx ON dish_image_report (household_id, created_at);
CREATE INDEX dish_image_report_created_idx ON dish_image_report (created_at);
