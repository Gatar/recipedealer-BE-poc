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
- Failed attempts: 5 per user name / 15 min, 50 in total / hour (in memory, reset on restart).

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
- Recipe limit (user, 2026-11-25): `household.recipe_limit`, configurable per household, new households start with
  `DEFAULT_RECIPE_LIMIT` 40, NULL = no limit (the default household). Counts live recipes; checked with the household
  row locked (`Households.fullRecipeLimit`) at a NEW request (409 `recipe_limit_reached`) and when a stored NEW is
  applied (also auto-NEW): it then stays pending, capture `needs_attention` / `RECIPE_LIMIT_REACHED`; sending NEW again
  applies it once there is room. The admin changes it (`PATCH /v1/admin/households/{id}`); a lower limit removes
  nothing.
- Claude budget (user, 2026-11-25: the prepaid API credit must not be spent by strangers): `household.llm_budget_usd`
  per calendar month (UTC), new households `DEFAULT_LLM_BUDGET_USD` 1.00, NULL = none (the default household).
  `LlmBudget.spent` sums `cost_usd` of the household's runs (not comparisons), taggings and translations of the
  month. Checked before a call starts (the last call may go a little over): an LLM step job ends with
  `LLM_BUDGET_EXCEEDED`, the cascade does not go on to the next LLM step (the heuristic's partial result still
  applies; nothing at all → `needs_attention` / `LLM_BUDGET_EXCEEDED`), forced extraction is 409
  `llm_budget_exceeded`, tagging and translation are not requested.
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
  everything but **edits only through specific actions** (no raw table editor): household name / recipe limit / Claude
  budget, user role, user deletion, device revocation, enrollment, re-read with AI, backups, API key check. Added the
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
