-- Household data exports: the limit of one app export per household within 30 days and the record of every export
-- (app or admin). A started export that failed or was cut off does not count.
CREATE TABLE household_export (
    id           uuid PRIMARY KEY,
    household_id uuid        NOT NULL REFERENCES household (id),
    source       text        NOT NULL CHECK (source IN ('app', 'admin')),
    device_id    uuid REFERENCES device_token (id),
    started_at   timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    failed_at    timestamptz,
    CHECK ((source = 'app') = (device_id IS NOT NULL))
);
CREATE INDEX household_export_household_idx ON household_export (household_id, started_at);
