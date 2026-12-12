-- Default dish images (docs/dish-images.md in the meta-repo): a recipe without any photo gets a sketch of its dish.
-- Haiku names the dish (dishKey, generic English); one image per key, shared by all households, generated once by
-- FLUX (Black Forest Labs) or shipped in the starter catalog. Everything here is system cost, never a household's.

-- One shared image per dish key. No household data: the key and the description come from the key alone.
CREATE TABLE dish_image (
    dish_key               text PRIMARY KEY,
    description            text,
    status                 text        NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'ready', 'failed', 'blocked')),
    source                 text        NOT NULL CHECK (source IN ('generated', 'catalog')),
    blob_sha256            char(64) REFERENCES blob (sha256),
    media_type             text,
    model                  text,
    prompt_version         text,
    seed                   bigint      NOT NULL DEFAULT 42,
    attempts               int         NOT NULL DEFAULT 0,
    next_attempt_at        timestamptz,
    error                  text,
    -- The household whose recipe asked for the key first (abuse tracing, new-key limit); cleared by the purge.
    requested_by_household uuid REFERENCES household (id) ON DELETE SET NULL,
    created_at             timestamptz NOT NULL DEFAULT now(),
    ready_at               timestamptz
);
-- thumbnailKind asks "is this thumbnail a sketch?" for every row of the sync feed.
CREATE UNIQUE INDEX dish_image_blob_idx ON dish_image (blob_sha256);
CREATE INDEX dish_image_due_idx ON dish_image (next_attempt_at) WHERE status = 'pending';
CREATE INDEX dish_image_household_idx ON dish_image (requested_by_household, created_at);

-- Every paid call for a key (description by Claude, each FLUX attempt incl. regenerations): the global fuse sums it.
CREATE TABLE dish_image_cost (
    id             uuid PRIMARY KEY,
    dish_key       text          NOT NULL,
    kind           text          NOT NULL CHECK (kind IN ('describe', 'generate')),
    model          text,
    status         text          NOT NULL CHECK (status IN ('succeeded', 'failed')),
    error          text,
    input_tokens   bigint,
    output_tokens  bigint,
    credits        numeric(10, 3),
    latency_ms     bigint,
    cost_usd       numeric(12, 6),
    created_at     timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX dish_image_cost_created_idx ON dish_image_cost (created_at);

-- The current dish of a recipe: the key named for its title (null = nothing to draw). Deleted with the recipe's purge
-- (the recipe row stays as a tombstone, so explicitly).
CREATE TABLE recipe_dish (
    recipe_id  uuid PRIMARY KEY REFERENCES recipe (id),
    title      text        NOT NULL,
    dish_key   text,
    source     text        NOT NULL CHECK (source IN ('naming', 'sample')),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX recipe_dish_key_idx ON recipe_dish (dish_key);

-- Every naming call (Claude): system cost, counted against the global fuse and the household's naming limit, never
-- against the household's LLM budget. Holds the recipe's title: deleted with the recipe / household.
CREATE TABLE dish_naming (
    id                          uuid PRIMARY KEY,
    recipe_id                   uuid          NOT NULL,
    household_id                uuid          NOT NULL,
    title                       text          NOT NULL,
    dish_key                    text,
    status                      text          NOT NULL CHECK (status IN ('succeeded', 'failed')),
    prompt_version              text          NOT NULL,
    error_type                  text,
    error                       text,
    model                       text,
    input_tokens                bigint,
    cache_creation_input_tokens bigint,
    cache_read_input_tokens     bigint,
    output_tokens               bigint,
    latency_ms                  bigint,
    cost_usd                    numeric(12, 6),
    created_at                  timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX dish_naming_household_idx ON dish_naming (household_id, created_at);
CREATE INDEX dish_naming_recipe_idx ON dish_naming (recipe_id);
CREATE INDEX dish_naming_created_idx ON dish_naming (created_at);

-- Global pause of generation after the provider refused the account (no credits, bad key); resumed by the admin.
CREATE TABLE dish_image_state (
    id           boolean PRIMARY KEY DEFAULT true CHECK (id),
    paused_at    timestamptz,
    pause_reason text
);
INSERT INTO dish_image_state (id) VALUES (true);
