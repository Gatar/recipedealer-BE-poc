-- Stage 8 (docs/accounts-simplification.md §8): a deleted household can be restored until purge_after; its devices
-- are paused meanwhile. The originals and the captures that never became a recipe go at once (sources_removed_at:
-- done). An empty household gets purge_after = deleted_at (permanent at once). Households deleted before this
-- migration keep purge_after NULL and are purged as before (coalesce with deleted_at).
ALTER TABLE household
    ADD COLUMN purge_after        timestamptz,
    ADD COLUMN sources_removed_at timestamptz;

-- "Delete my household" from the website: a link mailed to an owner's login address (1 h, single use; only the
-- SHA-256 of the token is stored).
CREATE TABLE household_deletion_link (
    id           uuid PRIMARY KEY,
    token_hash   bytea       NOT NULL UNIQUE,
    household_id uuid        NOT NULL REFERENCES household (id) ON DELETE CASCADE,
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    used_at      timestamptz
);

-- Admin actions on a household that are not limit changes (restore, login code, permanent deletion). Kept after the
-- purge (no personal data: the action, the address role, the admin's login name).
CREATE TABLE admin_action (
    id           uuid PRIMARY KEY,
    household_id uuid        NOT NULL,
    action       text        NOT NULL CHECK (action IN ('restore', 'login_code', 'purge', 'delete')),
    detail       text,
    admin        text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX admin_action_household_idx ON admin_action (household_id, created_at);
