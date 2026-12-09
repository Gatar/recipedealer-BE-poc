-- Accounts rebuild (stage 4 of docs/accounts-simplification.md, no compatibility with app 1.x): one login per
-- household, held by its owner (Google or an e-mail with a one-time code); household members are names without
-- logins; devices join with a pairing code. Only account tables change here: recipes, revisions, keys, tags,
-- captures and photos are not touched (HouseholdMigrationTest checks their checksums).

-- Persons: every app_user becomes a person with the same id (captures, revisions and the AI ledger keep pointing to
-- it through their user_id columns). Passwords, roles, e-mail addresses and the global uniqueness of names go.
-- former_owner: the person had the role owner before this migration; only such a person may claim a migrated
-- household that has no owner yet (POST /v1/household/claim-owner).
ALTER TABLE app_user RENAME TO person;
ALTER TABLE person RENAME CONSTRAINT app_user_pkey TO person_pkey;
ALTER INDEX app_user_household_idx RENAME TO person_household_idx;
ALTER TABLE person ADD COLUMN former_owner boolean NOT NULL DEFAULT false;
UPDATE person SET former_owner = true WHERE role = 'owner' AND deleted_at IS NULL;
DROP INDEX app_user_name_key;
ALTER TABLE person DROP COLUMN password_hash;
ALTER TABLE person DROP COLUMN role;
ALTER TABLE person DROP COLUMN email;

-- The owner: the person the household's logins belong to. NULL for migrated households until a former owner claims
-- them. free_ai_carried: free AI recipes the owner's logins used in earlier households (free_ai_trace), counted
-- against the free plan's total.
ALTER TABLE household ADD COLUMN owner_person_id uuid REFERENCES person (id);
ALTER TABLE household ADD COLUMN free_ai_carried int NOT NULL DEFAULT 0;
-- unused since V26 (household_limit); a rollback to a backend before this migration restores the database anyway
ALTER TABLE household DROP COLUMN recipe_limit;
ALTER TABLE household DROP COLUMN llm_budget_usd;

-- Devices: names are no longer unique (a new session always adds a device); the model is detected by the app;
-- restore_secret_hash: SHA-256 of the secret the app keeps in Block Store for one exchange
-- (POST /v1/devices/rotate); owner_confirmed_until: the owner confirmed its login on this device until then.
DROP INDEX device_token_user_name_key;
ALTER TABLE device_token ADD COLUMN device_model text CHECK (length(device_model) <= 100);
ALTER TABLE device_token ADD COLUMN restore_secret_hash bytea UNIQUE;
ALTER TABLE device_token ADD COLUMN owner_confirmed_until timestamptz;

-- Password-era invitations and login codes are replaced by pairing codes.
DROP TABLE login_code;
DROP TABLE household_invitation;

-- The owner's logins: one primary (Google or e-mail), optionally one backup e-mail address. email_key: the address
-- normalized for comparisons (lower case; gmail.com / googlemail.com without dots and +suffix). An address belongs
-- to at most one household (checked by the application under a lock: the same owner may use one address for Google
-- and the backup). retired_at: replaced or removed by an identity change; it no longer logs in, but keeps its address
-- taken until retired_until (the revert link of the change), then it is deleted.
CREATE TABLE login_identity (
    id            uuid PRIMARY KEY,
    household_id  uuid        NOT NULL REFERENCES household (id),
    person_id     uuid        NOT NULL REFERENCES person (id),
    kind          text        NOT NULL CHECK (kind IN ('google', 'email')),
    role          text        NOT NULL CHECK (role IN ('primary', 'backup')),
    google_sub    text,
    email         text        NOT NULL CHECK (length(email) <= 254),
    email_key     text        NOT NULL,
    hosted_domain text,
    verified_at   timestamptz NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    retired_at    timestamptz,
    retired_until timestamptz,
    CHECK ((kind = 'google') = (google_sub IS NOT NULL)),
    CHECK (kind = 'email' OR role = 'primary')
);
CREATE UNIQUE INDEX login_identity_google_key ON login_identity (google_sub) WHERE google_sub IS NOT NULL;
CREATE UNIQUE INDEX login_identity_role_key ON login_identity (household_id, role) WHERE retired_at IS NULL;
CREATE INDEX login_identity_email_idx ON login_identity (email_key);

-- Tickets: proof of a verified identity (Google or e-mail code), single-use, 15 minutes. Only the hash is stored.
CREATE TABLE login_ticket (
    id            uuid PRIMARY KEY,
    ticket_hash   bytea       NOT NULL UNIQUE,
    kind          text        NOT NULL CHECK (kind IN ('google', 'email')),
    google_sub    text,
    email         text        NOT NULL,
    email_key     text        NOT NULL,
    hosted_domain text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL,
    used_at       timestamptz
);

-- One-time e-mail codes (6 digits, 15 minutes, at most two valid per address). code_hash: HMAC of address and code.
CREATE TABLE email_code (
    id         uuid PRIMARY KEY,
    email_key  text        NOT NULL,
    code_hash  bytea       NOT NULL,
    failures   int         NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    revoked_at timestamptz
);
CREATE INDEX email_code_key_idx ON email_code (email_key, created_at);

-- Google sign-in nonces already used (the nonce itself is stateless: random + expiry + HMAC).
CREATE TABLE google_nonce_used (
    nonce_hash bytea PRIMARY KEY,
    expires_at timestamptz NOT NULL
);

-- Pairing codes: a device of the household lets another device join. At most one unused code per person (who made
-- it); 48 hours, single-use. Only the hash is stored.
CREATE TABLE pairing_code (
    id             uuid PRIMARY KEY,
    household_id   uuid        NOT NULL REFERENCES household (id),
    person_id      uuid        NOT NULL REFERENCES person (id),
    code_hash      bytea       NOT NULL UNIQUE,
    created_at     timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL,
    used_at        timestamptz,
    used_by_device uuid REFERENCES device_token (id),
    revoked_at     timestamptz
);
CREATE UNIQUE INDEX pairing_code_person_key ON pairing_code (person_id) WHERE used_at IS NULL AND revoked_at IS NULL;
CREATE INDEX pairing_code_household_idx ON pairing_code (household_id);

-- Handing the household over: the owner proposes a person (24 h), that person accepts with its own login.
CREATE TABLE owner_transfer (
    id             uuid PRIMARY KEY,
    household_id   uuid        NOT NULL REFERENCES household (id),
    from_person_id uuid        NOT NULL REFERENCES person (id),
    to_person_id   uuid        NOT NULL REFERENCES person (id),
    created_at     timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL,
    accepted_at    timestamptz,
    cancelled_at   timestamptz
);
CREATE UNIQUE INDEX owner_transfer_open_key ON owner_transfer (household_id) WHERE accepted_at IS NULL AND cancelled_at IS NULL;

-- Changes of the owner's logins (primary changed, backup added / changed / removed, household handed over or
-- deleted). before: the owner and the active logins before the change ({"ownerPersonId", "identities": [{"id",
-- "role"}]}); the "Not me" link (revert_token_hash, 7 days) restores it and undoes every later change.
CREATE TABLE identity_change (
    id                uuid PRIMARY KEY,
    household_id      uuid        NOT NULL REFERENCES household (id),
    kind              text        NOT NULL,
    device_id         uuid REFERENCES device_token (id),
    before            jsonb       NOT NULL,
    revert_token_hash bytea UNIQUE,
    revert_until      timestamptz NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now(),
    reverted_at       timestamptz
);
CREATE INDEX identity_change_household_idx ON identity_change (household_id, created_at);

-- Free AI recipes used per login, kept across deleted households so that deleting and creating a household (or a
-- Gmail alias) gives no new free AI recipes. identity_hash: HMAC with the server secret of the Google sub or the
-- normalized address (no address stored). Deleted 24 months after the last use.
CREATE TABLE free_ai_trace (
    identity_hash bytea PRIMARY KEY,
    used          int         NOT NULL,
    last_used_at  timestamptz NOT NULL
);

-- Switches the admin flips without a deployment (e.g. email_login_disabled).
CREATE TABLE server_setting (
    name       text PRIMARY KEY,
    value      text        NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT now(),
    changed_by text
);
