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

Dated history, rejected options and migration notes: `docs/decisions.md` ("Accounts"). The reasons behind the
model: `../docs/accounts-simplification.md` (read one section, not the whole file).

## Accounts (V28)
The account endpoints of app 1.x (register, login, password, join, invitations, login codes, members,
`/v1/admin/users`) do not exist (404).

- Model: `person` (renamed `app_user`, same ids, so `user_id` columns in captures, revisions and the AI ledger still
  point to it; names not unique, 1–50 chars), `household.owner_person_id` (NULL for migrated households until a
  person with `former_owner` claims it), `device_token` (+ `device_model`,
  `owner_confirmed_until`; names not unique; the stage-4 `restore_secret_hash` was dropped in V31). Persons have no login; only the owner has `login_identity` rows
  (kind `google | email`, role `primary | backup`; backup is e-mail only; `retired_at` / `retired_until`).
  Promoting the backup swaps the roles: an e-mail primary becomes the backup, a Google primary is retired (backup is
  e-mail only); an identity change, undone through the mailed revert link.
- Login flow: Google (`GoogleSignIn`, server-signed nonce, single use in `google_nonce_used`) or e-mail code
  (`EmailCodes`: 6 digits, 15 min, 5 attempts, at most 2 valid, MX check via `DomainCheck`, limits per address /
  network / day in memory `SlidingWindows`, emergency switch `server_setting` `email_login_disabled`) → `Tickets`
  (single use, 15 min, SHA-256) → `SessionService` (`/v1/auth/sessions`, `pair`, `rotate`). Address matching
  (`EmailAddresses`, `LoginIdentities`): Gmail dots / `+` ignored; an address belongs to one household
  (`requireFree`, advisory lock); a Google login of a non-Gmail / non-Workspace address never opens a household by
  code → `addressTaken` / 409 `email_has_household`.
- Rights (`OwnerGuard`): owner actions need `owner_confirmed_until` on the calling device. `Use.KEEP` (ordinary
  actions): the owner's own device keeps it 15 min; another person's device uses it up. `Use.IDENTITY` (logins,
  handover, household deletion): always used up. 403 `owner_confirmation_required` / `owner_identity_required`.
- Identity changes (`IdentityChanges`): recorded **before** the change (snapshot of owner + logins), mail with a
  "To nie ja" link (`/revert#token`, 7 days) to the previous addresses; revert restores the snapshot, cancels
  handovers, drops all confirmations. Replaced logins stay `retired_until` 7 days so their address stays taken.
  `google_sub` is unique over retired rows too: a Google account coming back revives its old row (`LoginIdentities.add`,
  same id, so older links still work); setting the login that already has the role changes nothing and sends no mail.
- Devices (`DeviceSlots`): limit `devices` (plan, 10) under the household row lock; full → 409
  `device_limit_reached` with `replaceCandidate` (least recently used); `replaceDeviceId` revokes it. Revoked →
  401 `device_revoked` with `reason` (`person_removed`, `household_deleted`, else `device_revoked`) so the app can
  say why (`DeviceTokenService.Revoked`, written by `SecurityConfig`'s entry point).
- Pairing codes: 10 chars (`HouseholdService.CODE_ALPHABET`), SHA-256, 48 h, one live per person, never for the owner.
  A new phone: restore keys (below); `rotate` keeps the old device working.
- Free AI trace (`FreeAiTrace`): HMAC of normalized identities with `used`; a new household starts with
  `free_ai_carried`; deleted 24 months after last use (`AuthJanitor`, hourly; also expired tickets, codes, nonces,
  old pairing codes, transfers and identity changes after 30 days).
- Mail (`mail` package): SMTP (Scaleway, one key for prod and stage), sent after commit on a virtual thread; stage
  uses `MAIL_FROM` with "(stage)" and `MAIL_SUBJECT_PREFIX` `[STAGE] `; addresses of the test domain are never
  mailed, only logged with the whole subject (`Mail.forStageTestLog`, the login code: emulator tests read it from the
  stage log; every other log line uses `Mail.forLog`, digits masked, `MailTest` checks both). No `MAIL_HOST` → mails
  are only logged.
- Stage test path: `AUTH_TEST_TICKETS=true` (stage only) enables `POST /v1/admin/test-tickets` for
  `@test.recipedealer.com`; used by `StageRegressionTest` / the regression corpus.
- Google Play reviewers (`../docs/play-store-app.md` §5): `AUTH_REVIEW_EMAIL` + `AUTH_REVIEW_CODE` (6 digits, only in
  the server's environment and Play Console, both or neither, checked at startup). `EmailCodes.start` sends nothing for
  that address (202, no MX check); `verify` accepts the fixed code only while the admin switch `server_setting`
  `review_login_enabled` is on (`PATCH /v1/admin/login-settings` `reviewLoginEnabled`, dashboard "Logowanie"), off by
  default; the usual wrong-code limits apply. The login is an ordinary e-mail login (founds / enters its household).
- Sample pack (stage 6, V29): `recipe/SamplePack` loads `resources/samples/starter.json` (Polish) and
  `starter-en.json` (English; the same dishes), both validated at startup, and `HouseholdService.found` copies one
  into every household founded by a login (USER revisions of the founder). `household/StarterLanguage` picks it from
  the app's `language`, for the starter tag titles too: Polish for `pl` or none (older apps), else English.
  `recipe.sample_pack` holds the pack name (`starter-1` in both files), the only way the server recognizes a sample
  (never by title / content). A new or changed sample title needs its sketch key in `dish-catalog/catalog.json`.
  Samples are outside the recipe limit, also after an edit (`Households.fullRecipeLimit`, `AiLedger.liveRecipes`,
  `usage.recipes`); RecipeView and the sync feed say `sample: true`. Admin-made households get none. The app bundles
  byte-identical copies of both files (`RecipeDealerAndroid/app/src/main/assets/samples/`) for its preview mode:
  change them together. The regression run deletes them from its household first (a szarlotka case would wait for a decision).
- Restore keys (V30; Block Store is not used, see decisions): `auth/RestoreKeys` + `auth/WebAuthn`
  (minimal CBOR, COSE → SPKI, ES256). The device registers the public half (`POST /v1/me/restore-key/options`,
  `PUT /v1/me/restore-key`, one per device); a new phone signs a stateless HMAC challenge (`POST /v1/auth/restore/
  options`, `POST /v1/auth/restore` → `restore_ticket`, the key not used yet) and `POST /v1/devices/rotate` with the
  ticket uses the key up (`RestoreKeys.consume`, same transaction as the new device). rpId `recipedealer.com` in
  both environments; `user.id` = the environment's host (the app reads it from `userHandle`). Origin, user presence
  and sign count are not checked (the system binds the key to the package; the get is silent). `GET /v1/me`
  `restoreKey`. Tests: `RestoreKeyTest`,
  `WebAuthnTest`.
- Pages `/j`, `/revert` and `/delete` (`web/PageController`, `static/pages/`): own security chain, strict CSP, fragment read
  with `textContent` only; Caddy routes them on recipedealer.com (`deploy/edge/Caddyfile`).
- Rate limits for wrong codes (`LoginRateLimiter`, keys `pairing`, `restore`, `email_code`): 5 per key and address
  / 15 min, 20 per address / hour (IPv6 /64; loopback exempt only from the per-address one). In memory.
- Tests: `HouseholdRightsTest` (rights, confirmations, handover, revert, parallel joins), `LoginTest`,
  `HouseholdMigrationTest` (checksums of untouched tables across V28). Test doubles `TestMail`, `TestGoogle`,
  `TestDomains` (`.invalid` has no MX); helpers in `TestAuth`.
- Households: at most `MAX_HOUSEHOLDS` (default 20, production 40 in `.env`) live, 10 new per hour (in memory); the default household cannot be
  deleted. Deleting (V32, `data-lifecycle.md`): `HouseholdService.deleteHousehold(id, how[, forGood])` sets
  `purge_after` = now + `HOUSEHOLD_RESTORE_DAYS` (30); devices are **paused**, not revoked
  (`DeviceTokenService.Paused` → `BearerTokenFilter.PAUSED` → 403 `household_deleted` with `householdName`,
  `restorableUntil`, written by `SecurityConfig`'s entry point); empty household (no own recipe, no capture) or the
  admin's purge: `purge_after` = now, devices revoked, and the next ticket frees the logins without waiting for the purge
  (`LoginIdentities.releaseDeleted`), so the owner can found a new household at once. A login of the owner gets `deletedHousehold` in the Ticket
  (`household` null) and only `POST /v1/auth/household/restore` (`SessionService.restoreHousehold`: a paused device of
  the household goes on, token null; else a new owner device; `freshStart` deletes recipes + unapplied captures after
  the commit, `HouseholdSources.deleteUnapplied`). Founding with that login: 409 `household_deleted`. Website deletion:
  `auth/DeletionLinks` (`/delete` page, `/v1/auth/deletion/start|preview|confirm`, link 1 h, single use, SHA-256; same
  202 whether mailed or not; 3 mails per address and 10 requests per client within an hour). `POST
  /v1/devices/disconnect` (paused or working device leaves). Admin: restore, login code (only an e-mail login), purge,
  recorded in `admin_action`. Tests: `HouseholdDeletionTest`.

## Admin dashboard
- `https://<server>/admin/`: static page (`static/admin/`: `index.html`, `admin.css`, `admin.js`, vanilla JS, Polish
  UI) in the admin security chain; the browser's Basic login prompt, no login form. Views of everything but **edits
  only through specific actions** (no raw table editor): household name, limits and plans, person name and removal,
  device name and revocation, enrollment, creating and deleting households, re-read with AI, backups, API key check,
  the e-mail login switch, the social video, crash report and feedback switches (`ServerSettings`, `server_setting`
  `social_video_media_disabled` / `crash_reports_disabled` / `feedback_enabled`, `/v1/admin/client-settings`, partial updates; the app
  reads them from the public `GET /v1/client-config`, `ClientConfigController`). The admin assigns no logins or owners. Content edits (recipes, tags, captures) are
  deliberately not in the dashboard.
- `household.tester`: a Google Play tester's household, ticked by hand in the "Domy" tab (`PATCH
  /v1/admin/households/{householdId}` `tester`), for measurements to leave out; the server cannot know who is a
  tester. Admin only: not in `GET /v1/me` or the export, no effect on limits.
- A household the admin creates has no persons and no owner (owner actions 409 `owner_missing`); devices come from
  admin enrollments.
- Admin Basic login: the admin chain has its own `DaoAuthenticationProvider` with `VerifiedPasswordCache` (a matching
  password is remembered as SHA-256 of password + hash for 15 min): the server's hash is bcrypt cost 14 (~1 s), and
  checking it on every request made the dashboard crawl (one check per thumbnail).
- Read endpoints across households in `AdminDashboardController` (`/v1/admin/overview`, `persons`, `recipes`,
  `captures`, `llm-costs`, `blobs/{sha256}`), at most 500 rows each.
- `AdminAuthRateLimiter` counts only failed logins with credentials (a browser's first request has none).
  `SameOriginFilter`: a changing admin request with a foreign `Origin` is 403 `cross_origin` (CSRF: the browser
  keeps the Basic login). CSP `default-src 'self'`: no inline scripts or `style` attributes in the page (CSSOM in
  JS is fine). `admin.js` builds URLs from `location.origin` (a page opened as `https://user:pass@host/` would put the
  credentials into relative fetch URLs).
- Try it locally: `./mvnw spring-boot:test-run` (`TestRecipeDealerApplication`: Testcontainers DB, admin `admin` /
  `test-admin-password`), or the `backend-local` preview in `../.claude/launch.json`; the database starts empty.

## Plans, limits and the AI ledger (`../docs/accounts-simplification.md` §14)
- Package `plan`. Limits (`Limit`: column name in the DB, key in the API): `recipes`, `ai_total` / `aiTotal`,
  `ai_monthly` / `aiMonthly`, `captures_per_day`, `misses_per_day` / `aiMissesPerDay`, `devices`, `llm_budget_usd`.
  Plan catalog `plan_limit` (free: 25 recipes, 10 AI in total, fuse 0.50 USD; premium: 1000 recipes, 50 AI per
  month, fuse 5 USD; both 10 misses / 24 h, 100 captures / day, 10 devices), household overrides `household_limit`
  (optional `valid_until`), template for new households `new_household_limit` (40 recipes, fuse 1.00 USD;
  `Limits.applyTemplate` at creation, app and admin), history `limit_change` (every admin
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
- Blocked captures reuse the reasons the 1.x app knew:
  `LLM_BUDGET_EXCEEDED` for AI limit, miss limit and fuse (`message` differs: `ProcessingService.message(Gate)`),
  `RECIPE_LIMIT_REACHED` for recipes; forced extraction 409 `llm_budget_exceeded` / `recipe_limit_reached`.
- `LimitPoller` (worker on, every 5 min): `WaitingCaptures.sweepReservations` (reserved > 30 min with no queued /
  running job → released, capture `PROCESSING_FAILED`, `admin_alarm` `hanging_ai_reservation`), then `resume`
  (captures waiting with those reasons and no job: a waiting NEW is applied once there is room, others are reserved
  and enqueued from the first LLM step).
- `captures_per_day` is enforced at upload (`data-lifecycle.md`); `devices` by `DeviceSlots`.
- Admin: `AdminPlanController` (plans, template, household limits, premium, AI grants, alarms); dashboard tab
  "Plany i limity", per-household dialog "Limity", alarms in the overview. HouseholdView (`GET /v1/me`): `plan`,
  `premiumUntil`, `limits`, `usage`.
- Flyway `ignore-migration-patterns: ""`: an unknown applied migration (a newer backend's) fails startup instead of
  being ignored silently (rollback guard).
