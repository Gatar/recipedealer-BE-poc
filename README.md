# RecipeDealer backend (PoC)

Backend for RecipeDealer, a private recipe system for one household. Android devices (phones and a kitchen
tablet) send recipe *captures* (a structured recipe extracted on the phone plus all raw material); the backend
stores them forever, processes them asynchronously into versioned recipes, and serves browsing, sync, search
and editing.

## Architecture in short

- **Captures** are immutable raw input: the original JSON bytes and every attachment are content-addressed blobs
  (`BlobStore`, SHA-256), validated against the capture JSON Schema (`schemaVersion: 1`) shared with the Android
  app (`src/main/resources/schema/capture-v1.json`).
- **Processing runs** turn a capture into recipe candidates through an extraction cascade (`ExtractionCascade`):
  the phone's result (`PassthroughExtractor`), then Claude Haiku, then Claude Sonnet (`ClaudeExtractor`); a step
  runs only when the previous one fails validation (title, ingredients, steps). One job and one run per step. Jobs
  live in a PostgreSQL table (`FOR UPDATE SKIP LOCKED`, lease, exponential backoff, `needs_attention`).
  `ProvenanceGuard` keeps fields the user edited on the phone; candidates whose ingredients or steps come from
  `heuristic` / `ocr` / `page` / `llm` are marked `needsReview`.
- **Recipes** have identity keys (normalized canonical URL, JSON-LD `@id`) and immutable **revisions**
  (`MACHINE` or `USER`). Automatic changes never move a head the user wrote; equal content creates no revision
  (except a user save of an unchanged head that `needsReview`: it becomes a USER revision and clears the flag).
- **Deduplication** is the user's decision (NEW or UPDATE) based on candidates ranked by exact URL, then
  trigram title similarity. A decision may arrive before processing finishes and is applied later.
- **Thumbnails** are blobs too: the server downloads a recipe's web photo (`WebImageService`) and finds the photo
  in PDF attachments (`PdfImageService`, PDFBox: the largest image of the first page that has one), both in the
  background with the job worker. For photos and screenshots the LLM step points at the dish photo and
  `DishPhotoCropper` cuts it out (`dish_photo`); a photo the LLM did not read is the thumbnail as it is.
- **Editing** is online only: 5-minute edit lease (`Lock-Id`) plus `If-Match` on the head revision.

Stack: Java 25, Spring Boot 4.1, Maven, PostgreSQL 18 (`pg_trgm`, `unaccent`), `JdbcClient` with plain SQL,
Flyway, JUnit + Testcontainers. Deployed with Docker Compose (app, PostgreSQL, Caddy) on one ARM64 VPS.

## API

The full reference is [`docs/api.md`](docs/api.md): every endpoint with its request, responses and error codes.
`ApiDocumentationTest` fails the build when the code and that file list different endpoints.

In short: a household's owner logs in with Google or an e-mail code (`/v1/auth/google`, `/v1/auth/email/*`) and
gets a ticket; `POST /v1/auth/sessions` turns it into a device token (founding a household on the first login).
Other devices join with a pairing code (`POST /v1/auth/pair`) or move with a restore secret
(`POST /v1/devices/rotate`). Devices authenticate with `Authorization: Bearer <device token>`
and use `/v1/captures`, `/v1/recipes`, `/v1/tags`, `/v1/blobs`, `/v1/me` and `/v1/health`. The admin uses HTTP Basic on `/v1/admin/**` (enrollments, devices,
backups, LLM comparisons and reprocessing, API key check). Errors are `{"error": "...", "details": ["..."]}`.

## Local development

Requirements: JDK 25, Docker (for Testcontainers and the local stack).

```bash
export JAVA_HOME=/path/to/jdk-25
./mvnw verify                      # unit + integration tests against PostgreSQL 18.6 in a container
```

Run the app against a local database:

```bash
docker run -d --name rd-postgres -p 5432:5432 \
  -e POSTGRES_DB=recipedealer -e POSTGRES_USER=recipedealer -e POSTGRES_PASSWORD=recipedealer \
  -e POSTGRES_INITDB_ARGS="--encoding=UTF8 --locale=C.UTF-8" postgres:18.6

export RECIPEDEALER_ADMIN_USERNAME=admin
export RECIPEDEALER_ADMIN_PASSWORD_HASH="$(docker run --rm caddy:2.11.7 caddy hash-password --plaintext admin)"
./mvnw spring-boot:run             # http://localhost:8080, blobs in ./data/blobs
```

Configuration (environment variables): `DB_URL`, `DB_USER`, `DB_PASSWORD`, `BLOB_DIR`, `BACKUP_DIR`,
`RECIPEDEALER_ADMIN_USERNAME`, `RECIPEDEALER_ADMIN_PASSWORD_HASH` (bcrypt), `AUTH_SECRET` (required, at least 32
characters, `openssl rand -hex 32`; different on stage: signs Google nonces, keys the hashes of e-mail codes and the
free AI trace), `PUBLIC_URL` (links in mails and pairing QR codes),
`GOOGLE_CLIENT_ID` (web client id; without it Google sign-in answers 503), `AUTH_TEST_TICKETS` (stage only),
`MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM`, `MAIL_SUBJECT_PREFIX` (without `MAIL_HOST`
mails are only logged), `ANTHROPIC_API_KEY`, `MISTRAL_API_KEY`, `BFL_API_KEY` and `DISH_IMAGES_ENABLED` (default dish images), `DEADMAN_API_KEY_URL`,
`ADMIN_ALARM_MAIL_TO` (alarm mail when the Anthropic credit is used up; empty: dashboard and log only). The admin
credentials never
live in the database; without them the admin endpoints answer 401. Without
`ANTHROPIC_API_KEY` the LLM extraction steps are disabled (one WARN at startup); without `MISTRAL_API_KEY`
`POST /v1/transcriptions` answers 503.

Tests never call the Claude API (a stubbed client). The opt-in test against the real API costs a fraction of a cent:

```bash
CLAUDE_IT=true ANTHROPIC_API_KEY=sk-ant-... ./mvnw test -Dtest=ClaudeApiTest
```

## Deployment

Target: Hetzner CAX11 (ARM64, Ubuntu, Docker + Compose). Two stacks share the server since 2026-12-01: **production**
and **stage** (tests, the regression corpus), each its own compose project with its own database, blobs and secrets,
behind one Caddy in the `edge` project. Everything lives on the server disk, which Hetzner Backups cover:

| Path | Content |
|---|---|
| `/srv/edge` | `compose.yaml` and `Caddyfile` of the shared Caddy (from `deploy/edge/`) |
| `/srv/edge/caddy` | Caddy certificates and ACME account (moved from `/srv/recipedealer/caddy` on 2026-12-01) |
| `/srv/recipedealer/app` | production: `compose.yaml`, `Dockerfile`, JAR, scripts, `www/`, `.env` (secrets) |
| `/srv/recipedealer/postgres` | PostgreSQL data |
| `/srv/recipedealer/blobs` | Capture bodies and attachments (content-addressed) |
| `/srv/recipedealer/dumps` | Nightly `pg_dump` files (last 7), `pre-restore-*.dump` written by `restore.sh` |
| `/srv/recipedealer/backups` | On-request backups (`POST /v1/admin/backups`), kept until deleted |
| `/srv/recipedealer-stage/{app,postgres,blobs,backups}` | stage, same layout; no nightly dumps, no backups needed |

The stacks reach Caddy over the external Docker network `edge` (created once: `docker network create edge`) by the
aliases `prod-app` and `stage-app` (`APP_ALIAS`). Stage's `.env` (template `deploy/env.stage.example`) also sets
`COMPOSE_PROJECT_NAME=recipedealer-stage` and `COMPOSE_FILE=compose.yaml:compose.stage.yaml` (own image tag
`recipedealer-app:stage`, memory caps), so plain `docker compose …` in `/srv/recipedealer-stage/app` acts on stage.

**Pipeline.** `.github/workflows/ci.yml` builds and tests on every push. On `main` it deploys to **stage** (copies
the JAR and stack files with `scp`, `docker compose up -d --build`; the server builds the small image itself, no
registry) and then runs the **regression corpus** on stage (`regression/`, below). **Production is deployed only by
`.github/workflows/promote.yml`**, started by hand (Actions → Promote to production → Run workflow, optional commit
SHA): it takes the commit's JAR from its CI run, requires a green stage regression (input `force` skips that for an
urgent fix), deploys the app stack and Caddy, records the release in `/srv/recipedealer/releases.log` (one
tab-separated line: time, tag, SHA, CI run, promote run, force, actor, commit subject) and tags the commit
`prod-YYYY-MM-DD-HHMM`. GitHub refuses that tag when the promoted commit's `.github/workflows` differ from `main`'s
(the workflow token has no `workflows` permission; e.g. a rollback past a workflow change): the run then ends with a
warning and the commands to tag by hand, production is deployed. Re-running an old CI run can only redeploy stage.
Rollback: promote the SHA of an earlier line of `releases.log` (or `prod-…` tag); its JAR artifact is kept 30 days;
Flyway migrations only go forward.

### Regression corpus

The corpus lives in two places. Real captures (household data: pages, photos, PDFs) stay on the server in
`/srv/recipedealer-stage/regression/{cases,baseline.json}`, because this repository is public; the CI job copies them
into `regression/` over SSH before the run. The repository keeps only public fixtures (`web-jsonld-szarlotka`).
New cases are recorded with the app on stage and exported from the stage database (body blob + attachments) into
that directory; the baseline is approved by copying a run's `result.json` there.

`regression/cases/<id>/` holds frozen captures exactly as a phone sent them: `capture.json` (contract body;
`captureId` and `capturedAt` are replaced on every run), `attachments/` (files named like `attachments[].name`) and
`expect.json`. `StageRegressionTest` (opt-in with `REGRESSION_URL`; the CI job sets it with the secrets
`STAGE_ADMIN_USERNAME` / `STAGE_ADMIN_PASSWORD`) creates a fresh household on stage, gives it the tag catalog of `regression/tags.json` (a copy of production's;
automatic tagging only uses catalog tags), uploads every case, waits until
processing ends and checks the hard expectations:

| `expect.json` field | Check |
|---|---|
| `outcome` | `recipe` (status `done` with a recipe; a case that waits for a decision because another case's recipe looks similar is decided NEW by the test and noted in the report), `no_recipe` (`AWAITING_EXTRACTION`), `needs_decision` |
| `noRecipeReason` | with `no_recipe`: `only_title`, `elsewhere`, `incomplete`, `not_food` |
| `lastStep` | `{"equals": "heuristic"}` or `{"max": "haiku"}`: the cascade step whose result was applied |
| `title.containsAny` | words, case-insensitive |
| `ingredientsExclude` | words no ingredient line of the recipe may contain, case-insensitive (`["kokos"]`: an AI chat's later "no coconut milk") |
| `ingredientsContain` | words of which each must appear in some ingredient line, case-insensitive (`["krupczat"]`: a handwritten recipe read correctly) |
| `pending` | known gaps, same keys (now `ingredientsExclude`): reported in italics, never a failure; a draft prompt's comparison is checked against them |
| `ingredients`, `steps` | `{"min": …, "max": …}` on the recipe's ingredient / step lines (`needs_decision`: the first candidate's) |
| `needsReview`, `photo` | booleans (`photo`: the recipe has a thumbnail) |
| `language`, `tags.min` | the recipe's language (after `translateTo`), number of tags |
| `translateTo` | sent as the `Translate-To` header |
| `maxCostUsd` | extraction, tagging and translation cost of the recipe |

Differences to `regression/baseline.json` (title, counts, step, cost more than doubled) are only reported. The report
lands in the job summary and the `regression-report` artifact (`report.md`, `result.json`); copy an approved
`result.json` to the server's `baseline.json` (above) to make it the new baseline. A green run deletes its household, a red one
keeps it for analysis (the next run deletes it). Locally (outside the Claude Code sandbox, which cannot reach the
server): `REGRESSION_URL=https://stage.recipedealer.com REGRESSION_ADMIN_USER=… REGRESSION_ADMIN_PASSWORD=…
./mvnw test -Dtest=StageRegressionTest`, optionally `REGRESSION_CASES=id1,id2`.

### API end-to-end checks on stage

`E2ERunner` (`src/test/java/com/gatar/recipedealer/e2e/`) runs black-box API checks over real HTTP: logins and
sessions, household isolation, captures and decisions, sync, edits with locks and ETags, tags, blobs, rights,
deletion and restore, export, limits, crash reports, admin, error format. Check ids follow the release test plan
(meta-repo `docs/release-tests.md` §5). It creates its own households (`e2e …`, test tickets) and purges them; it never
sends wrong admin credentials. Two entry points:

- `StageE2ETest`: opt-in with `E2E_URL`, CI job `e2e` after the stage deploy, next to the regression (the promotion
  does not wait for it). Secrets: `STAGE_ADMIN_USERNAME` / `_PASSWORD`, optional `STAGE_REVIEW_EMAIL` / `_CODE`
  (reviewers' login check, skipped without them). Fails on P0 / P1 checks; the report is in the job summary and the
  `e2e-report` artifact (`report.md`, `results.json`). Locally (outside the sandbox): `E2E_URL=https://stage.recipedealer.com
  E2E_ADMIN_USER=… E2E_ADMIN_PASSWORD=… ./mvnw test -Dtest=StageE2ETest`.
- `E2ESelfTest`: the same checks against the local Testcontainers app in every build (P0 / P1 must pass; it drains
  the job queue and decides NEW itself, because integration tests switch the worker and auto-NEW off).

Three households per run: stage allows 10 new ones per hour, so avoid more than two pushes an hour while people test
on stage.

### First deployment

1. **Server directories and secrets** (as root on the server):

   ```bash
   mkdir -p /srv/recipedealer/{app,postgres,blobs,backups,dumps} /srv/edge/caddy
   docker network create edge
   chown 10001:10001 /srv/recipedealer/{blobs,backups}   # the app container runs as uid 10001
   ```

   Create `/srv/recipedealer/app/.env` from [`deploy/env.example`](deploy/env.example) with `chmod 600`.
   Generate the admin hash with
   `docker run --rm caddy:2.11.7 caddy hash-password --plaintext 'your-admin-password'` and put it in single
   quotes (it contains `$`).

2. **Firewall**: allow inbound 22/tcp, 80/tcp (ACME HTTP challenge), 443/tcp and 443/udp, in the Hetzner Cloud
   Firewall or with `ufw`.

3. **SSH key for GitHub Actions** (Actions secrets, not repository deploy keys: the workflow logs in to the
   server, the server never accesses GitHub): on your machine,
   `ssh-keygen -t ed25519 -f recipedealer-deploy -C github-actions -N ''`, append `recipedealer-deploy.pub` to
   `/root/.ssh/authorized_keys` on the server. In the GitHub repository settings → Secrets and variables →
   Actions add:
   - `SSH_PRIVATE_KEY`: content of `recipedealer-deploy`
   - `SSH_HOST`: the server's IPv4
   - optional `SSH_KNOWN_HOSTS`: output of `ssh-keyscan <host>` (otherwise the workflow scans the key on each run)
   - optional `SSH_USER` (default `root`)

4. **Push to `main`**, then promote the commit (Promote to production). The promotion also installs the backup cron
   entry, starts Caddy in `/srv/edge` and waits until the app answers. Caddy then requests the certificates; check
   with `docker compose -f /srv/edge/compose.yaml logs caddy`. Stage: the same directories under
   `/srv/recipedealer-stage` and its `.env` from `deploy/env.stage.example`.

5. **The app** has the server address built in (`SERVER_URL` in the app's `build.gradle.kts`); devices log in
   from the app or get a device token (next section).

### Domains

All on the user's Cloudflare account as DNS records only (proxy off, i.e. "DNS only"): Caddy gets the certificates
from Let's Encrypt itself (HTTP-01 on port 80 or TLS-ALPN-01 on 443, so Let's Encrypt must reach the VPS directly:
with the Cloudflare proxy on, issuing fails).

- `api.recipedealer.com` (A `2.31.66.200`, AAAA `2a01:4f8:c016:6343::1`): the API the app calls (releases from
  1.1.1). Releases up to 1.1.0 called `https://2.31.66.200`; the IP address is not served since 2026-11-27 (no site
  block, no certificate), so they cannot connect.
- `recipedealer.com` (A record): the website, static files from `www/` in this repository (the deploy copies them to
  `/srv/recipedealer/app/www`, mounted into Caddy as `/srv/www`): title page, `privacy.html` (privacy policy, the
  Google Play listing links it), `terms.html` (terms of service, Polish binding with an English translation; the
  app links it), `delete-account.html` (account deletion page for Google Play) and `app/` (`/app`: the address to give
  people who want the app; opens the Play Store on Android, a QR code elsewhere); a missing page gets `404.html`
  with status 404 (`handle_errors` in the Caddyfile; the backend's own 404s pass unchanged). `/admin`,
  `/admin/*` and `/v1/admin/*` are proxied to the app, so the admin dashboard opens at
  `https://recipedealer.com/admin/` (it works on `api.recipedealer.com` too).
- `www.recipedealer.com` (A record): redirects permanently to `https://recipedealer.com` with the same path.
- `stage.recipedealer.com` (A and AAAA): the stage stack, API and admin dashboard (`/admin/`), `X-Robots-Tag:
  noindex`. The debug app and the app's environment switch use it.

The Caddyfile is `deploy/edge/Caddyfile`. The build job validates it (`caddy validate`); only the promotion deploys
it (a stage deploy never changes how production is served) and runs `caddy reload` after `docker compose up`:
Caddy does not watch the mounted Caddyfile, and the container is not recreated when only its content changes. An invalid Caddyfile fails the reload (and the deploy step) while the old configuration keeps
running.

### Enroll a device

```bash
curl -u admin:'your-admin-password' -H 'Content-Type: application/json' \
  -d '{"personName":"Ania","deviceName":"Pixel 9"}' \
  https://<server>/v1/admin/enrollments
# → {"token":"rd_...","personId":"...","deviceId":"..."}   (the token is shown only once)

curl -u admin:'your-admin-password' https://<server>/v1/admin/devices
curl -u admin:'your-admin-password' -X DELETE https://<server>/v1/admin/devices/<deviceId>   # revoke
```

A new `personName` adds a person (a shared kitchen tablet can be its own person, `"personName":"Tablet"`); another
device of an existing person: `{"personId":"…","deviceName":"Tablet"}`. Admin enrollments skip the device limit and
assign no login; the app's normal way in is a login or a pairing code.

### Backups

`/srv/recipedealer/app/backup.sh` runs from `/etc/cron.d/recipedealer-backup` every day at 01:30 server time
(UTC), before the Hetzner backup window. It writes `pg_dump --format=custom` to `/srv/recipedealer/dumps`, keeps the
last 7 dumps, and pings `DEADMAN_URL` from `.env` if set (e.g. a healthchecks.io check). Log:
`/var/log/recipedealer-backup.log`. Blobs are not in the dump; they are files under `/srv/recipedealer/blobs`,
covered by the Hetzner server backup. Off-site backup is out of scope for v1.

### Backups on request

`POST /v1/admin/backups` writes one ZIP to `/srv/recipedealer/backups` with `database.dump` (`pg_dump --format=custom`,
taken by the app with the PostgreSQL 18 client in its image), `blobs/` (all blobs, same layout as the blob store) and
`manifest.json` (time, label, last Flyway migration, counts, SHA-256 of the dump). The dump is taken first, then the
blobs are copied, so the archive is consistent. Backups are never deleted automatically.

```bash
curl -u admin:'your-admin-password' -H 'Content-Type: application/json' -d '{"label":"core"}' \
  https://<server>/v1/admin/backups
curl -u admin:'your-admin-password' https://<server>/v1/admin/backups
curl -u admin:'your-admin-password' -OJ https://<server>/v1/admin/backups/recipedealer-<timestamp>-core.zip
```

### Restore

`/srv/recipedealer/app/restore.sh` (as root on the server) replaces the whole database with a backup ZIP (a path or a
name in `/srv/recipedealer/backups`) or a bare dump file (e.g. a nightly dump), and copies the backup's missing blobs.
It asks for confirmation (`--yes` skips it) and first saves the current database to
`/srv/recipedealer/dumps/pre-restore-<timestamp>.dump`; restoring that file undoes the restore.

```bash
/srv/recipedealer/app/restore.sh recipedealer-<timestamp>-core.zip
/srv/recipedealer/app/restore.sh /srv/recipedealer/dumps/recipedealer-<timestamp>.dump
```

A nightly dump has no blobs: restore `/srv/recipedealer/blobs` from the Hetzner backup of the same night if blobs
were lost too (blobs newer than the dump are harmless: they are just unreferenced).

### Household data export by e-mail

Every device exports its household in the app once per 30 days per household (`POST /v1/household/export`, terms
section 7). Another export within that time comes on request to privacy@recipedealer.com, free, within 30 days:

1. The request must come from a live login address of the household (dashboard → household → logins). Only the
   **owner** gets an export by e-mail: a member's address is unknown to the server, so a member is told to use the app
   (it shows the next date) or to ask the owner.
2. Download `https://api.recipedealer.com/v1/admin/households/<householdId>/export` (admin login in the browser; no
   limit, not counted against the household's) and send the ZIP **to that login address**, never to another one named
   in the mail, with a link to the privacy policy.
3. Too large for one mail: several mails, or `export.json` first and the photos after.
4. Requests that are clearly excessive (every few days) may be refused with a reason (GDPR Art. 12(5)).

### LLM extraction (Claude)

1. Create an API key in the Claude Console (console.anthropic.com → API keys), ideally in its own workspace with a
   spend limit, and put it into `.env` as `ANTHROPIC_API_KEY=sk-ant-...`. Never commit or print it.
2. Optional dead man's switch for the key: create a second healthchecks.io check (period 1 day, grace a few hours),
   put its URL into `.env` as `DEADMAN_API_KEY_URL`. Every day at 06:00 server time the app sends a minimal request
   (`max_tokens: 0` to Claude Haiku) and pings the URL only if it succeeds, so an invalid key or an empty account
   shows up as a missing ping. The app logs an ERROR with the error type and HTTP status, never the key.
3. `docker compose up -d` (the deploy job does it), then check the key at once:

   ```bash
   curl -u admin:'your-admin-password' -X POST https://<server>/v1/admin/api-key-check
   ```

Models, effort, timeouts and prices (USD per million tokens, taken from the pricing page; the cost of a run is stored
when it finishes) are in `application.yaml` under `recipedealer.llm`. Every capture whose phone result is incomplete
goes to Claude Haiku, and to Claude Sonnet if Haiku's result is incomplete too. Usage per run is stored on
`processing_run` and shown per recipe by `GET /v1/recipes/{recipeId}/extraction-stats`.

A new recipe the user did not tag gets tags from the catalog chosen by Claude Haiku (`recipedealer.tagging` in
`application.yaml`; `enabled: false` turns it off). Usage per tagging is stored in `auto_tagging` and shown in the
same stats as step `tagging`.

A new recipe from a capture uploaded with `Translate-To` (the app's setting "Tłumacz nowe przepisy na język
urządzenia") is translated by Claude Haiku before it is tagged (`recipedealer.translation`; usage in
`auto_translation`, step `translation` in the stats).

Admin tools (see `docs/api.md`):

```bash
# Compare models on some captures (never applied), then read the report side by side.
curl -u admin:'…' -H 'Content-Type: application/json' -X POST https://<server>/v1/admin/llm-comparisons \
  -d '{"captureIds": ["…"], "steps": ["haiku", "sonnet"]}'
curl -u admin:'…' "https://<server>/v1/admin/llm-comparisons?captureIds=…,…"
# Process captures again through the cascade (from Haiku), e.g. all that wait for extraction.
curl -u admin:'…' -H 'Content-Type: application/json' -X POST https://<server>/v1/admin/llm-extractions \
  -d '{"reason": "AWAITING_EXTRACTION"}'
```

### Server updates and hardening

Set up by hand on the server (not part of the promotion); redo it after rebuilding the server.

- **Automatic updates** (`unattended-upgrades`): Ubuntu security and `-updates`, plus Docker CE
  (`/etc/apt/apt.conf.d/52recipedealer-unattended`). Timers moved to the night with drop-ins in
  `/etc/systemd/system/apt-daily{,-upgrade}.timer.d/override.conf`: lists at 02:15, upgrade at 03:00 (both UTC, ±15
  min, after the 01:30 dump). A Docker upgrade restarts all containers for a few seconds. When an upgrade needs it
  (kernel, libc), the server reboots at 04:00 UTC; containers come back by their `unless-stopped` policy. Log:
  `/var/log/unattended-upgrades/unattended-upgrades.log`; a dry run: `unattended-upgrade --dry-run -d`.
- **SSH**: keys only, root with a key only (Ubuntu defaults), plus `X11Forwarding no`, `MaxAuthTries 3`,
  `LoginGraceTime 30` in `/etc/ssh/sshd_config.d/10-recipedealer.conf` (check with `sshd -t` before
  `systemctl reload ssh`).
- **fail2ban**, SSH jail only (`/etc/fail2ban/jail.local`), deliberately gentle: 10 failures in 10 min → ban for
  10 min, growing up to 1 h. Password login is off, so it mostly cuts log noise, and the admin works from mobile
  internet (CGNAT: a shared, changing IP, so no `ignoreip`). Only rejected keys count (`Connection closed by
  authenticating user … [preauth]`, too many auth failures), not timeouts or dropped connections. Bans survive a
  reboot (fail2ban's database); root has no password, so the Hetzner console is no way around a ban unless one is set.
  `journalmatch = _SYSTEMD_UNIT=ssh.service` is needed: OpenSSH 9.8+ logs failures from `sshd-session`, and the stock
  filter matches `_COMM=sshd` only, so it never bans. Status: `fail2ban-client status sshd`; unban:
  `fail2ban-client set sshd unbanip <ip>`.
- **Firewall**: `ufw` is off; the Hetzner Cloud Firewall (Hetzner console, not visible from the server) should allow
  only 22/tcp, 80/tcp, 443/tcp and 443/udp. Postgres and the app publish no ports.
- **Pinned images** are not updated by apt: `postgres:18.6` in `compose.yaml` and `caddy:2.11.7` in
  `deploy/edge/compose.yaml` (and the `caddy hash-password` command above). Bump them now and then by a commit → stage
  → promotion. A Postgres minor version is a drop-in; a major version needs a dump and restore. The app's base image
  (`eclipse-temurin`) is pulled again by each build.

### Operations

- Logs: `docker compose logs -f app` (in `/srv/recipedealer/app`).
- Diagnostics: the image is a full JDK, e.g. `docker compose exec app jcmd 1 Thread.print`.
- The app runs with `-Xmx1g` and the default GC.
- Failed processing jobs end in capture status `needs_attention` with reason `PROCESSING_FAILED`; a Claude key or
  credit problem with `LLM_UNAVAILABLE` (not retried: fix the key, then reprocess with
  `{"reason": "LLM_UNAVAILABLE"}`).
- Used-up Anthropic credit or a reached spend limit: alarm `anthropic_credit` in the dashboard and a mail to
  `ADMIN_ALARM_MAIL_TO` from `.env`. It ends by itself within 15 minutes of a top-up; then read the waiting captures
  again (dashboard tab "Zrzuty", or the reprocessing above).
