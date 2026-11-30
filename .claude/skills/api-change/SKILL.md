---
name: api-change
description: Checklist for changing the RecipeDealer REST API end to end (backend endpoint, request / response field, error code, capture contract) and the Android client that uses it. Use when adding, changing or removing an endpoint, a field or an error code, when changing capture-v1.json, or before calling an API feature done.
---

# API change (backend + app)

Lesson from the PoC: the app first implemented only the upload. An API feature is done only when every endpoint the
app's flow needs exists, is documented, and the app handles it, including an older backend. Rules:
`../../../../CLAUDE.md` ("Contract between app and backend", "Deployment order"); backend paths below are relative to
`RecipeDealerBE-PoC/`, app paths to `RecipeDealerAndroid/`.

Before starting backend work nobody asked for, ask the user.

## 1. Design the flow first

List every call the app's flow makes (read, write, error, retry, poll) and the endpoints it needs, before writing
code. Check each against `docs/api.md`. Report missing ones together with the plan.

## 2. Backward compatibility (backend deploys first)

The installed app on the phones / tablet must keep working with the new backend:
- New fields and endpoints are **additive and optional**; nothing the installed app sends or reads is removed or
  renamed, no field becomes required, no status code or error code changes meaning.
- Incompatible change to the capture contract: new `schemaVersion` + a new schema file in both repos; never edit
  `capture-v1.json` in place. Do not invent fields.
- A new Flyway migration file, never an edited applied one.

If something cannot stay compatible, stop and ask the user.

## 3. Backend

- Controller + service; errors `{"error": "...", "details": ["..."]}`, English messages, a specific `error` code for
  every case the app must tell apart.
- Device endpoints are household-scoped: ids from the path through `Households.requireCapture` / `requireRecipe`
  (404 like an unknown id), lists filtered in SQL. Add the endpoint to `COVERED` in
  `src/test/java/com/gatar/recipedealer/household/HouseholdIsolationTest.java` **with a real cross-household case**
  (or in `HouseholdAccountsTest` for caller / own-household endpoints); `everyDeviceEndpointIsCovered` fails until
  you do.
- Integration test for the endpoint (unique titles / URLs per test, see `TestCaptures`).
- Data collected, processors, retention or deletion changed → `www/privacy.html` in the same commit.

## 4. Documentation, same commit as the code

- `docs/api.md`: one `### METHOD /path` heading per endpoint, spelled like the Spring mapping, in the right section;
  request and response fields, status codes, error codes. `ApiDocumentationTest` catches only missing or extra
  endpoints: **review field and error-code changes by hand**.
- `docs/RecipeDealer.postman_collection.json` (v2.1): same change, no secrets (token as a variable). No test checks
  it.
- Capture contract changed: both copies byte-identical:
  `cmp RecipeDealerAndroid/schema/capture-v1.json RecipeDealerBE-PoC/src/main/resources/schema/capture-v1.json`
  (from the `RecipeDealer` folder).

## 5. App client (when the app uses the endpoint)

- `app/src/main/java/com/gatar/recipedealer/api/BackendClient.kt` (→ `ApiResult`) and response DTOs in
  `api/ApiModels.kt`. Backend `recipe` objects stay `JsonObject` (`RecipeJson.merge` keeps keys the app does not
  model).
- Older backend tolerated: a 404 without the backend's `not_found` code = missing route (`isMissingRoute` in
  `ui/ApiTexts.kt`) → a Polish "Serwer nie obsługuje jeszcze …" text; new optional request fields are **omitted when
  empty**, so an old backend accepts the old body.
- New error codes: Polish texts in `ui/ApiTexts.kt` (without the server's English details). 401 / 403 / 429 with an
  endpoint-specific code are `Failed`, not `Unauthorized` / `Retry`.
- ETag: built from `headRevisionId` (`etagOf`), never read from the header (Caddy's gzip rewrites it).
- Tests in `app/src/test/java/com/gatar/recipedealer/api/BackendClientTest.kt` (request shape, new codes, missing
  route).

## 6. Verify

- Backend: `./mvnw verify "-DargLine=-Djava.io.tmpdir=$TMPDIR"` (in the background, several minutes).
- App: `./gradlew :app:testDebugUnitTest -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Djava.io.tmpdir=$TMPDIR" "-PtestTmpDir=$TMPDIR"`.
- Walk the flow from step 1 again: every call has an endpoint, a doc entry, client code and an error text.
- Commit backend and app separately (two repos). Deploy the backend first (`deploy-backend` skill), then verify the
  app against production on the emulator (test data with unique titles, cleaned up afterwards), then release
  (`release-apk` skill in `RecipeDealerAndroid`).

## 7. Report

Endpoints and fields changed, compatibility argument, docs / Postman / isolation test updated, test results, what
was verified where, and what is still to deploy or release.
