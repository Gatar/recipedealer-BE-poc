---
paths:
  - "src/main/java/com/gatar/recipedealer/auth/**"
  - "src/main/java/com/gatar/recipedealer/household/**"
  - "src/main/java/com/gatar/recipedealer/admin/**"
  - "src/main/resources/static/admin/**"
  - "src/test/java/com/gatar/recipedealer/auth/**"
  - "src/test/java/com/gatar/recipedealer/household/**"
  - "src/test/java/com/gatar/recipedealer/admin/**"
---

# Accounts, households, admin dashboard

## Accounts (agreed 2026-10-27)
- Self-service: `POST /v1/auth/register` (needs the household `REGISTRATION_CODE`; without it registration is
  disabled) and `POST /v1/auth/login`; both return a new device token. Admin enrollment stays, without a password and
  beyond the limit.
- At most `MAX_USERS` (10) users per household (since 2026-11-25; before: in total). Passwords: no rules, bcrypt, at
  most 72 bytes (rejected, not truncated).
- Tokens do not expire. A working device = user + device name (case ignored; partial unique index on working devices,
  V23): logging in (or enrolling) again with the name of a working device replaces that device's token and keeps its
  id; a new name adds a device. A revoked device frees its name (user, 2026-11-26) and stays revoked; other users may
  use the same names.
- `DELETE /v1/admin/users/{userId}` (and `DELETE /v1/me`) delete for good (user, 2026-11-27; `deleted_at`, V24): name,
  e-mail, password, device names and tokens wiped, devices revoked, locks and login codes dropped, name and limit slot
  freed. The row and its device rows stay only because immutable captures and the history point to them (no author
  name shown); the user's recipes stay in the household.
- Users without a password (admin-enrolled) set one with `PUT /v1/me/password` and their token; changing it needs
  the current password.
- Failed attempts (`LoginRateLimiter`, since 2026-12-08 without a global lock): 5 per key / 15 min (a user name
  across all addresses; shared code keys `registration`, `invitation`, `login_code` per client address), 20 per
  client address / hour (IPv6 per /64; loopback not limited per address). Address from Caddy's `X-Forwarded-For`
  (`forward-headers-strategy: framework`; Caddy has no `trusted_proxies`, so it replaces a client's header). In
  memory, reset on restart.

## Households (agreed 2026-11-25, stage 1 of the multi-household plan)
- One household per user (`app_user.household_id`, role `owner | member`; existing users = owners of the default
  household `Households.DEFAULT_ID`, V19). User names stay unique across households (login by name alone).
- `household_id` on `capture`, `recipe`, `recipe_key`, `tag_category` / `tag` / `recipe_tag`, `user_photo`;
  everything else follows its capture or recipe. Identity keys, tag names and uploaded photos are per household (the
  same page or picture in two households = two recipes / two photo rows, one blob file).
- Device endpoint scoping and `HouseholdIsolationTest`: see `CLAUDE.md` ("Household scoping").
- Registration code and admin enrollment (without `householdId`) add users to the default household.

## Household accounts (agreed 2026-11-25, stage 2)
- Anyone creates a household (`POST /v1/auth/households`, no code) and becomes its owner. Limits (user, 2026-11-25:
  redefined closer to the Play Store): `MAX_HOUSEHOLDS` 20 live households incl. the default one, at most 10 new per
  hour (in memory), `MAX_USERS` 10 users **per household** (was: in total).
- Recipe limit and Claude budget (user, 2026-11-25; the prepaid API credit must not be spent by strangers): replaced
  2026-12-08 by plans and limits (below). The columns `household.recipe_limit` / `llm_budget_usd` stay unused
  (COMMENT in V26) so the previous backend can still start after a rollback; drop them in a later migration.
- Joining: owners create single-use invitation codes (8 characters without 0/O/1/I/L, shown as `ABCD-EFGH`, SHA-256
  stored, 48 h); `POST /v1/auth/join`; wrong codes count in `LoginRateLimiter` (key `invitation`).
- Roles `owner | member`; owner-only: rename, delete household, roles, remove members, invitations; members revoke
  only their own devices. A household always keeps an owner while it has members (409 `last_owner`).
- E-mail addresses (user, 2026-11-26; for a password reset later by user name or address): `app_user.email` (V22),
  required for every owner, optional for members; shape check only (`AccountService.EMAIL`), no verification; unique
  among live users, case ignored (partial unique index). Only a user with an address becomes an owner (409
  `member_email_required`, also in the admin's user edit). Owners from before V22 keep working: their owner actions
  (`HouseholdService.requireOwnerWithEmail`: rename, roles, removing members, invitations, login codes) are 409
  `email_required` until they set one with `PATCH /v1/me`; deleting the household and devices stay possible.
- Login codes (user, 2026-11-26): an owner creates one for any user of the household
  (`POST /v1/household/members/{userId}/login-code`, table `login_code`, same format and TTL as invitations, a new one
  revokes the user's earlier ones); `POST /v1/auth/login-code` logs a device into that account; wrong codes count in
  `LoginRateLimiter` (key `login_code`). Simplified on purpose (user, 2026-11-26: the owner vouches): `deviceName`
  optional ("Urządzenie"). A code may be made for one working device of the user (`login_code.device_id`, V23): it
  then logs in as that device (its name). Like a password login, the name of a working device replaces that device's
  token: no duplicates (user, 2026-11-26, replacing the earlier " (2)" numbering).
- Deleting is permanent (account: `DELETE /v1/me`; household: `DELETE /v1/household`, never the default one), see
  `.claude/rules/data-lifecycle.md`.

## Admin dashboard (agreed 2026-11-25, stage 2.5)
- `https://<server>/admin/`: static page (`static/admin/`: `index.html`, `admin.css`, `admin.js`, vanilla JS, Polish
  UI) in the admin security chain; the browser's Basic login prompt, no login form. User, 2026-11-25: views of
  everything but **edits only through specific actions** (no raw table editor): household name, limits and plans,
  user role, user deletion, device revocation, enrollment, re-read with AI, backups, API key check. Added the
  same day (user: admin actions, not content): user name and password, device name, creating and deleting households,
  invitation codes to any household. Content edits (recipes, tags, captures) are deliberately not in the dashboard.
- A household the admin creates has no users; the first user who joins it with an invitation becomes its owner
  (`HouseholdService.join`: no live owner → owner). Admin invitations have `created_by` NULL (V21), shown as "admin".
- Admin Basic login: the admin chain has its own `DaoAuthenticationProvider` with `VerifiedPasswordCache` (a matching
  password is remembered as SHA-256 of password + hash for 15 min): the server's hash is bcrypt cost 14 (~1 s), and
  checking it on every request made the dashboard crawl (one check per thumbnail).
- Read endpoints across households in `AdminDashboardController` (`/v1/admin/overview`, `users`, `recipes`,
  `captures`, `llm-costs`, `blobs/{sha256}`), at most 500 rows each.
- `AdminAuthRateLimiter` counts only failed logins with credentials (a browser's first request has none).
  `SameOriginFilter`: a changing admin request with a foreign `Origin` is 403 `cross_origin` (CSRF: the browser
  keeps the Basic login). CSP `default-src 'self'`: no inline scripts or `style` attributes in the page (CSSOM in
  JS is fine). `admin.js` builds URLs from `location.origin` (a page opened as `https://user:pass@host/` would put the
  credentials into relative fetch URLs).
- Try it locally: `./mvnw spring-boot:test-run` (`TestRecipeDealerApplication`: Testcontainers DB, admin `admin` /
  `test-admin-password`), or the `backend-local` preview in `../.claude/launch.json`; the database starts empty.

## Plans, limits and the AI ledger (agreed 2026-12-08, stage 1 of `../docs/accounts-simplification.md` §14)
- Package `plan`. Limits (`Limit`: column name in the DB, key in the API): `recipes`, `ai_total` / `aiTotal`,
  `ai_monthly` / `aiMonthly`, `captures_per_day`, `misses_per_day` / `aiMissesPerDay`, `devices`, `llm_budget_usd`.
  Plan catalog `plan_limit` (free: 25 recipes, 10 AI in total, fuse 0.50 USD; premium: 1000 recipes, 50 AI per
  month, fuse 5 USD; both 10 misses / 24 h, 100 captures / day, 10 devices), household overrides `household_limit`
  (optional `valid_until`), template for new households `new_household_limit` (40 recipes, fuse 1.00 USD: what
  households had before; `Limits.applyTemplate` at creation, app and admin), history `limit_change` (every admin
  change: who, old / new, `unlimited` vs not set). NULL value = no limit. Effective = override while valid, else the
  plan's (`Limits.effective`). The default household has all 7 overridden with "no limit" (V26); other households
  got their old recipe limit and budget as overrides.
- Plan = `premium` while an active `entitlement` covers now (`source` admin today, play / promo / partner later),
  else `free`. The admin revokes only non-Play ones.
- Months are Polish calendar months (`Limits.MONTH_START`, Europe/Warsaw), for AI recipes and the cost fuse.
- `ai_ledger`: `usage` (one per capture, unique index; `reserved` → `used`; `covered_by` plan | credit), `grant`
  (extra AI recipes from the admin), `miss` (AI read, no recipe). `AiLedger.reserve` runs before the capture's first
  AI step in the same transaction as the capture state lock, then locks the household row (lock order: capture
  state → household): fuse → existing usage OK → recipes (live + reserved ≥ limit; skipped for a capture already
  applied to a recipe) → misses in 24 h → plan allowance (plan-covered total / this month) → credits (grants minus
  credit-covered usages) → else blocked. Applied AI result → `used`; error / NonRetryable / terminal job failure →
  reservation deleted; AI answered without a recipe → miss. The admin's re-read counts like a forced extraction;
  admin comparisons do not count.
- Blocked captures reuse the reasons the 1.x app knows (the rebuild without 1.x compat comes in stages 4–5):
  `LLM_BUDGET_EXCEEDED` for AI limit, miss limit and fuse (`message` differs: `ProcessingService.message(Gate)`),
  `RECIPE_LIMIT_REACHED` for recipes; forced extraction 409 `llm_budget_exceeded` / `recipe_limit_reached`.
- `LimitPoller` (worker on, every 5 min): `WaitingCaptures.sweepReservations` (reserved > 30 min with no queued /
  running job → released, capture `PROCESSING_FAILED`, `admin_alarm` `hanging_ai_reservation`), then `resume`
  (captures waiting with those reasons and no job: a waiting NEW is applied once there is room, others are reserved
  and enqueued from the first LLM step). On the first deploy this also re-reads old `LLM_BUDGET_EXCEEDED` captures of
  households that are allowed now.
- `captures_per_day` is enforced at upload since stage 2 (`data-lifecycle.md`); `devices` is stored and shown, not
  enforced yet (stage 4).
- Admin: `AdminPlanController` (plans, template, household limits, premium, AI grants, alarms); dashboard tab
  "Plany i limity", per-household dialog "Limity", alarms in the overview. HouseholdView (`GET /v1/me`) keeps
  `recipeLimit`, `llmBudgetUsd`, `llmSpentUsd` for the 1.x app and adds `plan`, `premiumUntil`, `limits`, `usage`.
- Flyway `ignore-migration-patterns: ""`: an unknown applied migration (a newer backend's) fails startup instead of
  being ignored silently (rollback guard).
