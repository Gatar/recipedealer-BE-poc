-- Plans, limits and the AI ledger (stage 1 of docs/accounts-simplification.md in the meta-repo, §14).
--
-- Limit names (one vocabulary for plans, household overrides and the template for new households):
--   recipes           live recipes
--   ai_total          AI recipes in total (deleting a recipe frees nothing)
--   ai_monthly        AI recipes per calendar month (Polish time)
--   captures_per_day  captures in the last 24 h (enforced from stage 2)
--   misses_per_day    AI readings that found no recipe in the last 24 h
--   devices           working devices (enforced from stage 4)
--   llm_budget_usd    hidden monthly cost fuse of the household (USD, Polish month)
-- A NULL value means "no limit".

CREATE TABLE plan_limit (
    plan  text          NOT NULL CHECK (plan IN ('free', 'premium')),
    name  text          NOT NULL CHECK (name IN ('recipes', 'ai_total', 'ai_monthly', 'captures_per_day',
                                                 'misses_per_day', 'devices', 'llm_budget_usd')),
    value numeric(12, 2) CHECK (value >= 0),
    PRIMARY KEY (plan, name)
);
INSERT INTO plan_limit (plan, name, value) VALUES
    ('free', 'recipes', 25), ('free', 'ai_total', 10), ('free', 'ai_monthly', NULL),
    ('free', 'captures_per_day', 100), ('free', 'misses_per_day', 10), ('free', 'devices', 10),
    ('free', 'llm_budget_usd', 0.50),
    ('premium', 'recipes', 1000), ('premium', 'ai_total', NULL), ('premium', 'ai_monthly', 50),
    ('premium', 'captures_per_day', 100), ('premium', 'misses_per_day', 10), ('premium', 'devices', 10),
    ('premium', 'llm_budget_usd', 5.00);

-- A household's own value of a limit, instead of its plan's, until valid_until (NULL: no end). No row = plan value.
CREATE TABLE household_limit (
    household_id uuid          NOT NULL REFERENCES household (id),
    name         text          NOT NULL CHECK (name IN ('recipes', 'ai_total', 'ai_monthly', 'captures_per_day',
                                                        'misses_per_day', 'devices', 'llm_budget_usd')),
    value        numeric(12, 2) CHECK (value >= 0),
    valid_until  timestamptz,
    PRIMARY KEY (household_id, name)
);

-- Overrides copied to every new household when it is created (empty: new households get their plan alone).
CREATE TABLE new_household_limit (
    name        text          PRIMARY KEY CHECK (name IN ('recipes', 'ai_total', 'ai_monthly', 'captures_per_day',
                                                          'misses_per_day', 'devices', 'llm_budget_usd')),
    value       numeric(12, 2) CHECK (value >= 0),
    valid_until timestamptz
);

-- Who changed which limit when. Values as text: NULL = not set (plan value), 'unlimited', or the number.
CREATE TABLE limit_change (
    id           uuid PRIMARY KEY,
    scope        text        NOT NULL CHECK (scope IN ('plan', 'household', 'template')),
    plan         text,
    household_id uuid,
    name         text        NOT NULL,
    old_value    text,
    new_value    text,
    old_until    timestamptz,
    new_until    timestamptz,
    changed_by   text        NOT NULL,
    changed_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX limit_change_household_idx ON limit_change (household_id, changed_at);

-- Premium for a household. Plan of a household = premium while an active entitlement is in its period, else free.
CREATE TABLE entitlement (
    id             uuid PRIMARY KEY,
    household_id   uuid        NOT NULL REFERENCES household (id),
    plan           text        NOT NULL CHECK (plan IN ('premium')),
    source         text        NOT NULL CHECK (source IN ('play', 'admin', 'promo', 'partner')),
    starts_at      timestamptz NOT NULL DEFAULT now(),
    ends_at        timestamptz,
    state          text        NOT NULL DEFAULT 'active' CHECK (state IN ('active', 'revoked')),
    product_id     text,
    purchase_token text UNIQUE,
    purchased_by   uuid,
    note           text,
    created_by     text        NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX entitlement_household_idx ON entitlement (household_id);

-- The AI ledger of a household:
--   usage  one capture an AI step read: 'reserved' before the first AI step, 'used' once AI gave the applied
--          recipe (removed on failure or "no recipe"); covered by the plan's allowance or by a credit
--   grant  + amount AI recipes (admin, pack, partner)
--   miss   AI answered but found no recipe (counts towards misses_per_day)
-- Kept when recipes or captures are deleted (no foreign key to the capture); goes only with the household.
CREATE TABLE ai_ledger (
    id           uuid PRIMARY KEY,
    household_id uuid        NOT NULL REFERENCES household (id),
    kind         text        NOT NULL CHECK (kind IN ('usage', 'grant', 'miss')),
    state        text        CHECK (state IN ('reserved', 'used')),
    covered_by   text        CHECK (covered_by IN ('plan', 'credit')),
    capture_id   uuid,
    user_id      uuid,
    amount       int,
    source       text        CHECK (source IN ('admin', 'pack', 'partner')),
    note         text,
    created_by   text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    used_at      timestamptz,
    CHECK ((kind = 'usage') = (state IS NOT NULL AND covered_by IS NOT NULL AND capture_id IS NOT NULL)),
    CHECK ((kind = 'grant') = (amount IS NOT NULL AND amount > 0 AND source IS NOT NULL)),
    CHECK (kind <> 'miss' OR capture_id IS NOT NULL)
);
-- A capture counts once, whatever retries and re-reads happen.
CREATE UNIQUE INDEX ai_ledger_usage_capture_key ON ai_ledger (capture_id) WHERE kind = 'usage';
CREATE INDEX ai_ledger_household_idx ON ai_ledger (household_id, kind, created_at);
CREATE INDEX ai_ledger_reserved_idx ON ai_ledger (created_at) WHERE state = 'reserved';

-- Things the admin should look at (e.g. an AI reservation left behind by an interrupted job).
CREATE TABLE admin_alarm (
    id           uuid PRIMARY KEY,
    kind         text        NOT NULL,
    household_id uuid,
    capture_id   uuid,
    message      text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    resolved_at  timestamptz
);
CREATE INDEX admin_alarm_open_idx ON admin_alarm (created_at) WHERE resolved_at IS NULL;

-- Today's per-household limits become overrides; the default household has no limits at all.
INSERT INTO household_limit (household_id, name, value)
SELECT '00000000-0000-7000-8000-000000000001', name, NULL
FROM (VALUES ('recipes'), ('ai_total'), ('ai_monthly'), ('captures_per_day'), ('misses_per_day'), ('devices'),
             ('llm_budget_usd')) AS limits (name)
WHERE EXISTS (SELECT 1 FROM household WHERE id = '00000000-0000-7000-8000-000000000001');
INSERT INTO household_limit (household_id, name, value)
SELECT id, 'recipes', recipe_limit FROM household WHERE id <> '00000000-0000-7000-8000-000000000001';
INSERT INTO household_limit (household_id, name, value)
SELECT id, 'llm_budget_usd', llm_budget_usd FROM household WHERE id <> '00000000-0000-7000-8000-000000000001';

-- DEFAULT_RECIPE_LIMIT (40) and DEFAULT_LLM_BUDGET_USD (1.00) become the template for new households.
INSERT INTO new_household_limit (name, value) VALUES ('recipes', 40), ('llm_budget_usd', 1.00);

-- No longer read (kept one release so that the previous backend still starts on this schema; dropped later).
COMMENT ON COLUMN household.recipe_limit IS 'unused since V26: household_limit';
COMMENT ON COLUMN household.llm_budget_usd IS 'unused since V26: household_limit';
