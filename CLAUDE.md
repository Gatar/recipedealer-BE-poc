# RecipeDealer backend (PoC)

Spring Boot backend for the RecipeDealer Android app (`../RecipeDealerAndroid`, separate repo).
Shared rules (language, contract, deployment order, VPS, permission pitfalls): `../CLAUDE.md`.

## Rules
- Build in milestones (see README); keep the build green; one commit per milestone.
- Data access: `JdbcClient` + plain SQL, no JPA. Migrations: Flyway, one file per milestone, never edit an applied one.
- Server-generated IDs are UUIDv7; `captureId` comes from the phone.
- All time comparisons (locks, jobs) use the database clock (`now()`).
- Pin library and image versions; check current stable versions instead of relying on memory.
- API documentation: `docs/api.md`, one `### METHOD /path` heading per endpoint, spelled like the Spring mapping.
  Update it in the same commit as any API change; `ApiDocumentationTest` fails on missing or extra endpoints.
  The Postman collection `docs/RecipeDealer.postman_collection.json` (v2.1, no secrets in it) follows the same
  changes; no test checks it. Checklist: `api-change` skill (`../.claude/skills/`).
- Where knowledge goes: rules, cross-cutting invariants and pitfalls here; notes for one area in `.claude/rules/`
  (loaded when matching files are read or edited), written as the current state; dated history, measurements and
  rejected options in `docs/decisions.md`. Keep this file short.

## Area notes (`.claude/rules/`, read the file when working on the area)
- `llm.md`: extraction cascade, Claude requests and errors, auto-NEW, dish photo cut-out, photos kept in content,
  speech-to-text of reels (Mistral).
- `tags-translation.md`: tag catalog, automatic tagging (prompt `t2`), translation (`r2`).
- `accounts-households.md`: the accounts rebuild (persons, owner logins, Google / e-mail codes, tickets, sessions,
  pairing codes, owner confirmation, identity changes, mail), devices, households, plans and limits, AI ledger,
  admin dashboard.
- `dish-images.md`: default dish images (Haiku names the dish, FLUX sketch shared by dish key, catalog, limits,
  admin).
- `data-lifecycle.md`: backups, household data export, crash reports, feedback, capture deletion, permanent deletion and purge, photo storage (WebP), uploads, web
  and PDF photos.

## Decisions (agreed 2026-10-21)
- Versions: Spring Boot 4.1.1 (manages Flyway, Testcontainers 2.x, JUnit 6, Jackson 3), PostgreSQL 18.6,
  networknt json-schema-validator 3.0.6 (3.0.7+ needs Jackson 3.2, Boot manages 3.1), bucket4j_jdk17-core 8.21.0, java-uuid-generator 5.2.0,
  eclipse-temurin 25 JDK image, Caddy 2.11.7, TwelveMonkeys imageio-webp 3.15.3, Ubuntu `webp` 1.3.2 (2026-11-27).
- Phone contract details (from the Android code): attachment parts are named like `attachments[].name`;
  errors `{"error": "...", "details": ["..."]}`; health body contains `"ok"`; provenance is a flat map
  (`title`, `ingredients`, `steps`, ...) with stages `jsonLd | microdata | pluginHits | heuristic | ocr | page | manual | user`.
  `needsReview` when ingredients/steps come only from `heuristic`, `ocr` or `page` (and every LLM result, stage `llm`).
- Identity keys come from `raw.web.canonicalUrl` (fallback `source.url`) and `raw.web.jsonLdRecipeId`.
- Admin rate limit: 5 failed admin authentications per hour, global (not per IP), then 429 for all admin calls.
- `DELETE /v1/recipes/{id}` (tombstone in the sync feed; purged for good).
- Nightly `pg_dump` at 01:30 server time via host cron; keep the last 7 dumps.
- Upload limits: 25 MiB per file, 50 MiB per request (Spring "MB" = MiB, Caddy `50MiB`).
- `DB_PASSWORD` stays as it is (Postgres is not published); never publish port 5432.

## Cross-cutting invariants
- **Household scoping**: every device endpoint scopes by `DevicePrincipal.householdId`: ids from the path go through
  `Households.requireCapture` / `requireRecipe` (404 like an unknown id), lists / search / sync / candidates filter in
  SQL, background jobs take the household of their capture or recipe. `GET /v1/blobs` serves only blobs the
  household uses (`BlobController.VISIBLE`). A capture id another household used is 409 `capture_id_taken`.
  `HouseholdIsolationTest` covers every device endpoint and fails when a new one is added without a case.
- **Immutable history**: capture tables and revisions are append-only; deleting needs the transaction-local switch
  `set_config('rd.delete_capture', 'on', true)` (V15, V24). Deletion is permanent (purge in the background).
- **AI costs**: a household's Claude calls (extraction, tagging, translation) and speech-to-text calls (Mistral,
  `transcription`) record usage and `cost_usd` and check the household's monthly cost fuse before they start
  (`LlmBudget`, effective `llm_budget_usd`, Polish month; admin comparisons are not counted). AI extraction of a
  capture also needs a reservation in `AiLedger` (plan limits) before its first AI step; every path that ends a
  reading settles it (used / released / miss).
- **Photos**: new photos are stored as WebP ≤ 1280 px (`Images.photo`; exceptions in `data-lifecycle.md`); only
  current photos are kept.
- Data collected, processors, retention or deletion changed → `www/privacy.html` in the same commit.

## Gotchas
- `@ConditionalOnProperty` is evaluated before `DynamicPropertyRegistrar` runs: test properties that switch beans
  (e.g. `recipedealer.worker.enabled=false`) go into `@SpringBootTest(properties = ...)` (see `IntegrationTest`).
- MockMvc does not enforce multipart size limits; `UploadLimitsTest` uses real HTTP.
- Tests share one database: use unique URLs/titles per test (see `TestCaptures.webCapture(id, url, title)`).
- `recipe.updated_at` is always set to `now()` (or later) in the writing transaction: the sync feed only returns
  changes older than the oldest open transaction (`RecipeQueryService.sync`), so a commit cannot land behind a
  client's cursor. A transaction left open (e.g. `psql` idle in `BEGIN`) holds new changes back from the feed.
- Candidates and revisions store the contract version of their content (`schema_version`); set it on every new
  content source.
- Unit tests that scale images need `java.awt.headless=true` (set in the surefire configuration); without it they
  hang on macOS.

## Build & test
- JDK 25 is on the PATH (Corretto); run `./mvnw` as is.
- `scripts/test.sh [TestClass[#method] …]` – unit + integration tests (Testcontainers, needs a running Docker) with
  the sandbox flag, printing only a summary (failed tests + first lines; full log in `target/test-run.log`); no
  argument = whole `./mvnw verify` (several minutes: run it in the background). The raw command needs
  `"-DargLine=-Djava.io.tmpdir=$TMPDIR"` in the Claude Code sandbox (the system temp dir is not writable); Docker is
  reached through `DOCKER_HOST` and `allowUnixSockets` in the user's settings.
- Local stack smoke test: copy `target/recipedealer.jar` next to the Dockerfile, create `.env` with
  `DATA_DIR=./local-data`, `docker network create edge` once (the app joins that external network),
  `docker compose up -d --build postgres app` (publish 8080 with an override file).
  In the Claude Code sandbox `--build` and image pulls fail (buildx cannot write `~/.docker/buildx`, pulls hit the
  keychain): use an override with `build: !reset null`, `image: recipedealer-app:latest`, `pull_policy: never` and
  the new JAR mounted over `/app/recipedealer.jar`; the user rebuilds the image outside the sandbox when the
  Dockerfile changes.
- Deploy: push to `main` deploys **stage** and runs the regression corpus there (`regression/`, README "Regression
  corpus"); **production only through `promote.yml`, started by the user by hand**. Claude never starts it
  (`deploy-backend` skill).
