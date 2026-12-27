# RecipeDealer API (v1)

The reference for every HTTP endpoint of the backend. The Android client is `api/BackendClient.kt` in
`RecipeDealerAndroid`.

**Keeping it current:** every endpoint has a `### METHOD /path` heading below, spelled exactly like its Spring
mapping (path variable names included). `ApiDocumentationTest` fails the build when an endpoint exists in the code
but not here, or the other way round. A change to a request, a response or an error code updates this file in the
same commit.

## Conventions

- **Base URL:** `https://<server>` (Caddy terminates TLS and compresses responses).
- **Authentication:**
  - `/v1/admin/**`: HTTP Basic with the admin credentials (`RECIPEDEALER_ADMIN_USERNAME` / `_PASSWORD_HASH`).
    After 5 failed admin logins within an hour every admin call answers 429 `too_many_requests` until the limit
    refills (one attempt every 12 minutes).
  - `/v1/auth/**` (logins, sessions, pairing, household restore, website deletion), `POST /v1/devices/rotate`,
    `POST /v1/devices/disconnect`, `GET /v1/client-config` and `POST /v1/diagnostics/crash-reports`: no
    authentication (rotate, disconnect and crash reports read a device token when given).
  - Everything else: `Authorization: Bearer <device token>`. A token comes from a Session (Logins and sessions) or an
    admin enrollment and does not expire. A missing or unknown token answers 401 `unauthorized`; a token of a revoked
    device (also a replaced one), a removed person or a deleted household answers 401 `device_revoked` with the field
    `reason`: `person_removed` (the person left or was removed), `household_deleted`, else `device_revoked`.
    A working device of a deleted household its owner can still restore (stage 8) is **paused**: every call answers
    403 `household_deleted` with `householdName` and `restorableUntil` (ISO time); after a restore the token works
    again, after the purge it answers 401 `unauthorized`.
- **JSON:** UTF-8, camelCase fields. Times are ISO-8601 UTC (`2026-10-26T16:30:00.123456Z`). IDs are UUIDs;
  server-generated ones are UUIDv7. Fields that have no value are `null`, except where marked *omitted when empty*.
- **Errors:** `{"error": "<code>", "details": ["<message>", …]}`. The code is stable and meant for the client; the
  details are English text for people. Common codes:

  | Status | `error` | When |
  |---|---|---|
  | 400 | `invalid_request` | Malformed JSON or multipart, invalid parameter or field |
  | 401 | `unauthorized`, `device_revoked` | No valid device token / admin credentials; the device was removed |
  | 403 | `household_deleted`, *(endpoint-specific)* | The household was deleted (paused device, above); not allowed, see the endpoint |
  | 404 | `not_found` | The resource does not exist. A 404 **without** this body means the route is missing (older backend) |
  | 409 | *(endpoint-specific)* | Conflict, see the endpoint |
  | 410 | `recipe_gone`, `recipe_deleted`, `recipe_merged` | The recipe was deleted or merged |
  | 413 | `payload_too_large` | Over 25 MiB per file or 50 MiB per request |
  | 422 | `email_domain_invalid` | The address's domain does not accept mail |
  | 429 | `too_many_requests`, *(endpoint-specific)* | Admin or login rate limit; a limit of the endpoint (`export_limit_reached`) |
  | 503 | *(endpoint-specific)* | A feature switched off on the server (Google, e-mail codes, transcription) |

  Errors may carry more fields next to `error` and `details` (e.g. `replaceCandidate` of `device_limit_reached`).

- **Households:** every person belongs to one household, and a device token acts for its person's household.
  Captures, recipes, tags, uploaded photos and blobs belong to one household: lists, search and the sync feed show only
  the caller's household, and an id of another household answers **404** `not_found` like an unknown id (a capture id
  already used by another household: 409 `capture_id_taken`). Persons the admin enrolls without `householdId` belong
  to the default household.
- **ETags:** a recipe's `ETag` is its head revision id, a blob's is its SHA-256. Caddy's gzip turns the header into
  a weak `W/"…"` tag; the server accepts both forms, and the app builds `If-Match` from `headRevisionId` rather than
  from the header.

## Shared objects

**Recipe** (`recipe` in recipe views, revisions and the sync feed; the body of an edit): the `recipe` object of the
capture contract, `$defs/recipe` in [`capture-v1.json`](../src/main/resources/schema/capture-v1.json). Edits are
validated against it.

**RecipeView** (`GET /v1/recipes/{recipeId}`, saving an edit):

```json
{
  "recipeId": "…", "headRevisionId": "…", "origin": "MACHINE | USER", "needsReview": false,
  "recipe": { … }, "sourceSummary": "kwestiasmaku.com", "thumbnailBlob": "<sha256>",
  "thumbnailKind": "photo | generated",
  "urls": ["https://…"], "tags": ["meal:dinner"],
  "createdAt": "…", "updatedAt": "…",
  "lock": {"lockedBy": "Ania (Pixel 9)", "expiresAt": "…"},
  "sample": true
}
```

Fields without a value are *omitted* (not `null`): `lock` unless someone holds the edit lease, `sourceSummary`,
`thumbnailBlob` and `thumbnailKind` without a thumbnail. `tags` are tag ids in catalog order. `sample: true` marks a
recipe of the sample pack (below); the field is omitted for other recipes.

`thumbnailBlob` is the server's copy of the recipe's photo:

- a photo uploaded from the phone (`POST /v1/blobs`) that `recipe.images[0]` names as `blob:<sha256>`: that blob;
- the photo `recipe.images[0]` (an http(s) URL), downloaded by the server in the background within about a minute
  after it becomes the head's photo; until then, or if the download fails, the next option applies;
- else the newest photo of a capture behind the recipe:
  - for photos and screenshots read by the LLM extraction: the photo of the dish the newest reading that found one
    cut out of the original and turned upright (a later reading that finds no dish keeps it); none when no reading
    found a dish (only the recipe text);
  - for photos and screenshots no LLM read (the phone's result was complete): the attachment itself;
  - for a PDF attachment: the largest image of the first page that has one, found by the server in the background
    within about a minute; none when the PDF has no images;
- else, only when the recipe has no `images[0]` at all, a default dish image: a hand-drawn sketch of the dish,
  generated by AI from the recipe's title and shared by every recipe of the same dish; it comes in the background
  some minutes after the last change (the recipe then appears again in the sync feed); none for a title that is not
  food or drink;
- else none (the field is omitted).

`thumbnailKind` says what `thumbnailBlob` is: `photo` (any of the photos above) or `generated` (the default dish
image; the app marks it as an AI illustration). Omitted with `thumbnailBlob`; older servers never send it
(treat a missing value as `photo`).

A recipe whose thumbnail arrives later comes again in the sync feed.

**CaptureView** (all capture endpoints):

```json
{
  "captureId": "…", "status": "accepted | processing | needs_decision | needs_attention | done",
  "reason": "AWAITING_EXTRACTION | PROCESSING_FAILED | LLM_UNAVAILABLE | LLM_REQUEST_REJECTED | LLM_BUDGET_EXCEEDED | TARGET_GONE | RECIPE_LIMIT_REACHED",
  "message": "…",
  "recipes": [{"recipeId": "…", "title": "…"}],
  "candidates": [{"index": 0, "title": "…", "ingredientCount": 9, "stepCount": 5, "needsReview": false,
                  "urls": ["https://…"], "resolution": "NEW | UPDATE", "targetRecipeId": "…"}],
  "receivedAt": "…", "capturedAt": "…", "sourceType": "…", "sourceUrl": "…", "title": "…",
  "noRecipeReason": "only_title | elsewhere | incomplete | not_food", "noRecipeLink": "https://…"
}
```

Every field without a value is *omitted*, not `null` (e.g. `reason` and `message` outside `needs_attention`).

- `recipes`: the recipes this capture created or updated.
- `candidates`: the extracted recipes. `resolution` and `targetRecipeId` are *omitted when empty* (no decision yet).
- `reason`:
  - `AWAITING_EXTRACTION`: no step could read a recipe (no ingredients or steps). The server does not try again by
    itself: force extraction again, or delete the capture if it is not a recipe. When Claude judged the source,
    `noRecipeReason` says why (*omitted otherwise*): `only_title` (nothing but a dish's name, hashtags, greetings),
    `elsewhere` (the source points to the recipe somewhere else; `noRecipeLink` is that address when it gives one),
    `incomplete` (a dish or its ingredients are named, but amounts and the way of preparing are missing; typical of
    social video posts that only advertise a dish), `not_food`.
  - `PROCESSING_FAILED`: processing failed after its retries.
  - `LLM_UNAVAILABLE`: automatic extraction could not run (the server's Claude API key is missing or invalid, or the
    account has no credit or reached its spend limit). Not retried; force extraction again once it is fixed.
  - `LLM_REQUEST_REJECTED`: the Claude API refused this capture's request (e.g. an attachment it cannot read).
  - `LLM_BUDGET_EXCEEDED`: the capture had no result without AI, and AI may not read it now (Households, "Plans and
    limits"; `message` says which limit): the household used the AI recipes of its plan, too many AI readings found
    no recipe in the last 24 hours, or the household's monthly cost limit is used up. The server reads the capture
    automatically once AI is allowed again (within minutes); forcing extraction again works too.
  - `TARGET_GONE`: the recipe chosen with UPDATE was deleted; decide again.
  - `RECIPE_LIMIT_REACHED` (status `needs_attention`): the household has as many live recipes as its limit. Either a
    NEW decision (also an automatic one) waits, or the capture was not read with AI (that would make a recipe the
    household has no room for). After a recipe is deleted or the limit is raised the server continues on its own
    (applies the waiting NEW, or reads the capture); sending the NEW resolution again works too, or choose UPDATE, or
    delete the capture.

**Extraction cascade.** Processing tries the steps in order and stops at the first result that passes validation
(title, at least one ingredient and one step; for LLM steps also a complete, schema-conforming answer):
the phone's own result (`heuristic`), then Claude Haiku (`haiku`), then Claude Sonnet (`sonnet`). A
handwritten recipe always goes on to Sonnet: Haiku's reading of it is rejected with the validation error
`handwritten` and only used when Sonnet gives no usable result. LLM steps read the
capture's attachments (photos, screenshots, PDFs) and the text the phone read (`raw`). When no step passes, the best
non-empty result is used and marked `needsReview`; when every result is empty, the capture waits with
`AWAITING_EXTRACTION`. LLM results always need review. Fields the user edited on the phone (provenance `user`) are
never changed. Without an API key on the server the cascade ends after the heuristic.

**Tagging of new recipes.** A recipe created by a NEW decision without tags (processing's own NEW, or the user's
without `tags`) gets tags from the catalog, chosen by Claude Haiku from its content; existing recipes and UPDATE
decisions are never tagged automatically. Only catalog tags are used; the model may choose none. The capture stays
`processing` until the tagging finished (a few seconds), so a sync after `done` already has the tags; a failed call
leaves the recipe without tags, the capture still goes on (`done`, or `needs_decision` with candidates left). Tags the
user set on the recipe in the meantime are kept. Nothing is tagged without an API key or with an empty catalog.

**Translation of new recipes.** A capture uploaded with the header `Translate-To` (see `PUT /v1/captures/{captureId}`)
asks to translate what it puts into a recipe into that language: a recipe it creates (any NEW decision), and the new
head of an UPDATE decision or of a re-read (`POST …/llm-extraction`). Only content whose `language` is known and
differs is translated; content already in the target language (a translation included) or without a language never
is.
Claude Haiku translates the title, servings text, group names, ingredients, steps and notes; quantities stay as
written, only units with a fixed factor (°F, oz, lb, fl oz, pint, quart, gallon, inch) are converted to metric with
the original in parentheses ("177°C (350°F)"), cups and spoons are not; a metric value the source already gives is
kept alone ("350°F (175°C)" → "175°C"). The translation becomes a new machine revision
(head, `language` set to the target); the original stays in the history. A new recipe is tagged after it, on the
translated text. The capture stays `processing` until both finished; a failed or rejected translation (an answer that
changes the number of groups or items) leaves the recipe in its language. A recipe whose head the user wrote is never
translated. Nothing is translated without an API key.

**Tag catalog** (`GET /v1/tags` and every catalog change):

```json
{"categories": [{"name": "meal", "title": "Posiłek",
                 "tags": [{"id": "meal:breakfast", "name": "breakfast", "title": "Śniadanie", "recipeCount": 3}]}]}
```

Names are `[a-z0-9]` words joined by single hyphens, at most 40 characters; titles are at most 60 characters.
Categories and tags are in the user's order.

**BackupInfo** (backup endpoints):

```json
{
  "name": "recipedealer-20261026T163000Z-core.zip", "sizeBytes": 1234567,
  "manifest": {"format": 1, "createdAt": "…", "label": "core", "schemaVersion": "7", "recipes": 42,
               "deletedRecipes": 1, "revisions": 60, "captures": 45, "blobs": 130, "blobBytes": 98765432,
               "dumpSha256": "…"}
}
```

`schemaVersion` is the last applied Flyway migration. `label` is `null` without a label; `manifest` is *omitted*
for a ZIP whose manifest cannot be read.

## Logins and sessions

Rebuilt 2026-12 (stage 4 of `docs/accounts-simplification.md`, no compatibility with app 1.x): one login per
household, held by its **owner**; the other people of a household are **persons** (names without logins); devices join
with a **pairing code** from any device of the household. Every login ends in a **ticket**; a ticket, a pairing code or
a restore secret gives a device a **Session**.

**Logins.** Google (an ID token with a server nonce) or an e-mail address with a 6-digit code. Rules for addresses
(§1 there): an address belongs to at most one household; gmail.com / googlemail.com addresses are compared without
dots and `+suffix`; a code sent to the address of a Google account opens its household only for Gmail and Google
Workspace accounts (the provider confirms those addresses). A household's owner has one primary login (Google or an
address) and optionally one backup address.

**Ticket** (`POST /v1/auth/google`, `POST /v1/auth/email/verify`, `POST /v1/admin/test-tickets`):

```json
{"ticket": "rt_…", "email": "ania@example.org", "expiresAt": "…",
 "household": {"householdId": "…", "name": "Dom", "ownerPersonId": "…",
               "persons": [{"personId": "…", "name": "Ania"}],
               "devices": {"limit": 10, "count": 3, "replaceCandidate": null}},
 "addressTaken": false, "deletedHousehold": null}
```

Single use, 15 minutes. `household`: the household this login opens (`null`: none, `POST /v1/auth/sessions` founds
one); `addressTaken`: no household opens, but the address belongs to one (a Google account's address outside Gmail and
Workspace), so it founds none (409 `email_has_household`). `devices`: see the device limit below.
`deletedHousehold` (stage 8): the login opens a deleted household that can still be restored,
`{"name": "Dom", "restorableUntil": "…", "recipes": 12}` (`recipes`: its own, samples left out); `household` is
`null` then, a session or a new household is 409 `household_deleted`, `POST /v1/auth/household/restore` restores it.

**Session** (`POST /v1/auth/sessions`, `POST /v1/auth/pair`, `POST /v1/devices/rotate`):

```json
{"token": "rd_…", "me": Me}
```

`token`: the device token (does not expire, shown only here). `me` as `GET /v1/me`. (The `restoreSecret` of the
stage-4 Block Store design was removed 2026-12-11; a new phone uses restore keys.)

**Device limit.** A household has at most `devices` working devices (plan limit, 10). A new session in a full
household answers 409 `device_limit_reached` with the field `replaceCandidate` (`{deviceId, deviceName, personId,
personName, lastUsedAt}`: the least recently used device); the same request with `replaceDeviceId` = that device
revokes it and goes on. Joins run under a household lock: parallel requests never exceed the limit.

**Rate limits.** Wrong pairing codes, restore tickets, deletion links and e-mail codes count as failed attempts: 5 per kind and client
address within 15 minutes, 20 per client address within an hour (IPv6: per /64); then 429 `too_many_requests`. E-mails
with a code: 5 per address within an hour and 10 within 24 hours, 10 per client address and 30 per network (IPv4 /24,
IPv6 /48) within an hour; 15 wrong codes per address within 24 hours void all its codes. At most 2 codes of an address
are valid at once (a new one voids the oldest); a code is valid 15 minutes and for 5 wrong attempts.

**Stage test path.** With `AUTH_TEST_TICKETS` (stage only) `POST /v1/admin/test-tickets` gives tickets for addresses
`@test.recipedealer.com` without a mail; those addresses skip the MX check and never get mail: the server logs the
address and the subject with the code instead (for emulator tests of the code screen).

### POST /v1/auth/google/nonce

**200** `{"nonce": "…"}`: signed by the server, valid 5 minutes, for one Google sign-in (the app passes it to
Credential Manager). **503** `google_disabled`: no Google client id on the server.

### POST /v1/auth/google

Body `{"idToken": "…"}` (Google ID token for the server's web client id, with the nonce above).

- **200** Ticket.
- **403** `invalid_google_token`: the token does not verify, the address is not verified by Google, or the nonce is
  missing, expired, forged or used.
- **503** `google_disabled`: no Google client id on the server.

### POST /v1/auth/email/start

Mails a login code. Body `{"email": "ania@example.org", "purpose": "login | owner_confirmation | new_address"}`
(`purpose` optional, default `login`; only the mail's text differs).

- **202** for every address whose domain accepts mail (whether it has a household or not).
- **400** `invalid_request`: not an address, or another purpose.
- **422** `email_domain_invalid`: the domain has no MX record.
- **429** `too_many_requests`.
- **503** `email_login_disabled`: the admin's emergency switch (`PATCH /v1/admin/login-settings`); Google and pairing
  codes keep working.

### POST /v1/auth/email/verify

Body `{"email": "ania@example.org", "code": "123456"}`.

- **200** Ticket. The other codes of the address stop working.
- **403** `invalid_code`: wrong, used, replaced or expired. Counts as a failed attempt.
- **429** `too_many_requests`.

The Google Play reviewers' address (server setting, given only in Play Console) has no mailed codes: `start` answers
202 without a mail, and its fixed code works here while the admin switch `reviewLoginEnabled` is on (else 403
`invalid_code`; the same wrong-code limits apply). Its login is an ordinary e-mail login: the first one founds a
household, later ones enter it.

### POST /v1/auth/sessions

A device for a login. Body `{"ticket": "rt_…", "personId": "…", "personName": "Ania", "householdName": "Dom",
"language": "pl", "deviceName": "Pixel 9", "deviceModel": "Pixel 9 Pro", "replaceDeviceId": "…"}`:
- the ticket opens a household: exactly one of `personId` (a person of that household, the owner included) and
  `personName` (a new person, 1–50 characters); the owner's new device is confirmed for 15 minutes (below);
- no household: a new one is founded (`householdName` optional, default `"Dom"`; `personName` required), the caller
  is its owner and the login its primary login. At most 20 households on the server and 10 new ones per hour.
  Free AI recipes the login already used in an earlier household count against the new one (`usage.aiCarried`).
  The new household gets the recipes of the current sample pack (`sample: true` in RecipeView and the sync feed;
  ordinary, editable recipes of the founding person, outside the recipe limit also after an edit),
  with their dish sketches when default dish images are on: the first sync already has `thumbnailBlob`.
  It also gets the starter tag catalog (ordinary tags, English ids such as `meal:breakfast`). `language` (optional,
  at most 35 characters, e.g. `pl` or `pl-PL`) sets the language of the sample recipes and of the tag titles: Polish
  for `pl` or when missing (older apps), English for any other language. It is ignored when the ticket opens a
  household.

`deviceName` 1–100 characters, `deviceModel` optional (at most 100).

- **201** Session.
- **400** `invalid_request`: both or none of `personId` / `personName`, bad names.
- **403** `invalid_ticket`.
- **404** `not_found`: `personId` is not a person of the household.
- **409** `email_has_household` (`addressTaken`), `household_limit_reached`, `household_deleted` (with
  `householdName` and `restorableUntil` while it can be restored), `device_limit_reached`.
- **429** `too_many_requests`: too many new households.

### POST /v1/auth/pair/preview

What a pairing code opens, without using it. Body `{"code": "ABCDE-FGHJK"}` (case, spaces and dashes ignored).

- **200** `{"household": {householdId, name, ownerPersonId, persons, devices}, "code": "ABCDEFGHJK"}` (as in the
  Ticket): the app shows "Kim jesteś?" with the owner greyed out and, in a full household, the device to replace.
- **403** `invalid_pairing_code`: wrong, used, replaced or expired. Counts as a failed attempt.
- **429** `too_many_requests`.

### POST /v1/auth/pair

Joins with a pairing code. Body `{"code": "ABCDE-FGHJK", "personId": "…", "personName": "Ania", "deviceName":
"Pixel 9", "deviceModel": "…", "replaceDeviceId": "…"}`; exactly one of `personId` / `personName`. The code is used up.

- **201** Session.
- **400** `invalid_request` · **404** `not_found` (person).
- **403** `invalid_pairing_code`; `owner_identity_required`: `personId` is the owner (the owner logs in with its
  login instead).
- **409** `device_limit_reached`, `household_deleted`.
- **429** `too_many_requests`.

### POST /v1/auth/restore/options

Restore keys (Credential Manager "Restore Credentials", accounts plan §6): the phone keeps an ES256 key pair that
Android copies to a new phone (device-to-device transfer, or the end-to-end encrypted Google backup); the server keeps
the public half per device (`PUT /v1/me/restore-key`). No body. **200** `{"requestJson": "…"}`: WebAuthn
PublicKeyCredentialRequestOptions for `GetRestoreCredentialOption` (rpId `recipedealer.com` in every environment,
empty `allowCredentials`, a server-signed challenge valid 5 minutes). The key's `userHandle` names the environment
that registered it (`recipedealer.com` = production, `stage.recipedealer.com` = stage).

### POST /v1/auth/restore

Body `{"credential": "<authenticationResponseJson of the RestoreCredential>"}`. Checks the challenge, the rpId hash
and the signature against the stored key (user presence and verification are not required: the get runs without UI;
the origin is not checked, the system binds the key to the app). Does not use the key up.

- **200** `{"restoreTicket": "rt_…", "expiresAt": "…", "household": {householdId, name, ownerPersonId, persons,
  devices}, "personId": "…", "deviceName": "…"}`: the household for "Kim jesteś?" (`personId` = the old device's
  person, preselected; the owner is selectable only when it is that person), the ticket for `POST /v1/devices/rotate`
  (single use, 15 minutes).
- **403** `invalid_restore_key`: unknown or used key, its device disconnected or its person removed, a bad challenge
  or signature. Counts as a failed attempt. The app then forgets the key and shows the welcome screen once.
- **409** `household_deleted` · **429** `too_many_requests`.

### POST /v1/devices/rotate

Exchanges a restore ticket (`POST /v1/auth/restore`, a new phone) for a new device. Body `{"restoreTicket": "rt_…",
"personId": "…", "deviceName": "…", "deviceModel": "…", "replaceDeviceId": "…"}`; all but the ticket optional. The new
device belongs to the old device's person, or to `personId` (another person of the household; the owner only when
the old device was the owner's). Name and model default to the old device's. The key is used up; **the old device
keeps working** (its `GET /v1/me` then says `restoreKey: false`).

- **201** Session (the new device registers its own restore key).
- **400** `invalid_request`: no ticket, bad names.
- **403** `invalid_restore_key`: ticket unknown, expired or used (counts as a failed attempt), key used meanwhile, old
  device gone. `owner_identity_required`: `personId` is the owner.
- **404** `not_found` (person) · **409** `device_limit_reached`.
- **429** `too_many_requests`.

### POST /v1/auth/household/restore

The owner restores the deleted household their login opens, within its restore period (stage 8). Body
`{"ticket": "rt_…", "freshStart": false, "deviceName": "Pixel 9", "deviceModel": "Pixel 9 Pro",
"replaceDeviceId": "…"}`. `freshStart` ("Zacznij od nowa"): all its recipes are deleted too (tombstones in the sync
feed) and the captures that never became a recipe; persons, devices, tags and limits stay. Paused devices work again
without rejoining. Called with the token of a paused device of that household: that device goes on (the owner's own
device gets the owner confirmation) and no device is added; otherwise a new device of the owner (`deviceName`
required, device limit as for a session). The owner's addresses get a mail.

- **200** `{"token": "rd_…" | null, "me": Me}`: `token` of the new device, `null` for a paused device (it keeps its
  token).
- **400** `invalid_request`: no `deviceName` for a new device.
- **403** `invalid_ticket`.
- **409** `nothing_to_restore` (the login opens no deleted household), `household_not_deleted`,
  `restore_period_over` (being purged), `device_limit_reached`.

### POST /v1/devices/disconnect

The calling device leaves for good (its token answers 401 `device_revoked` afterwards). Meant for a paused device
whose person chooses "Dołącz do innego domu" or "Zaloguj się lub załóż dom"; a working device may call it too.

- **204**.
- **401** `unauthorized`: no token of a working or paused device.

### POST /v1/auth/deletion/start

"Usuń dom" on the website (`https://recipedealer.com/delete`). Body `{"email": "ania@example.org"}`. If the address
is a live login of a household's owner (not the default household), it gets a link
`https://recipedealer.com/delete#<token>`, valid 1 hour, single use. Opening the link deletes nothing.

- **202** whether a mail went out or not (also past 3 mails per address within an hour: then nothing is sent).
- **400** `invalid_request`: not an address.
- **429** `too_many_requests`: over 10 requests per client address within an hour.

### POST /v1/auth/deletion/preview

What the link deletes, without using it up. Body `{"token": "…"}`.

- **200** `{"householdName": "Dom", "recipes": 12, "restoreDays": 30}` (`recipes`: its own, samples left out).
- **403** `invalid_deletion_link`: wrong, used, expired, or the household is deleted already. Counts as a failed
  attempt.
- **429** `too_many_requests`.

### POST /v1/auth/deletion/confirm

Uses the link up and deletes its household, as `DELETE /v1/household`. Body `{"token": "…"}`.

- **200** `{"restorableUntil": "…" | null}` (`null`: it had no recipe and is deleted for good at once).
- **403** `invalid_deletion_link` · **429** `too_many_requests`.

### POST /v1/auth/identity-change/revert

The "To nie ja" link of an identity-change mail (`https://recipedealer.com/revert#<token>`). Body `{"token": "…"}`.
Within 7 days of the change: the owner and its logins as they were before it (also undoing later changes), open
handovers cancelled, every owner confirmation in the household dropped.

- **204**.
- **403** `invalid_link`: wrong, used or older than 7 days.

## Households

A household has persons (names; two "Ania" are fine), their devices and at most one owner. Recipes, captures, tags and
photos belong to the household; recipes a person made stay when it leaves. At most 20 households on the server
(`MAX_HOUSEHOLDS`, the default household included). Deleting a household is permanent (purged a few minutes later
with all its data). Migrated households (accounts before the rebuild) have no owner until a person who was an owner
before claims it (`POST /v1/household/claim-owner`); owner actions answer 409 `owner_missing` until then.

**Rights.** Everyone: rename the household, rename oneself and one's devices, create a pairing code, leave. The
owner: rename and remove other persons and their devices, its logins, hand the household over, delete it.

**Owner confirmation.** Owner actions need the owner's login on the calling device: `POST
/v1/household/owner-confirmation` with a ticket of one of the owner's logins (the app asks for Google or a code and
repeats the action). Without it **403** `owner_confirmation_required`; with a login that is not the owner's **403**
`owner_identity_required`.
- On the owner's own device a confirmation holds 15 minutes, for any number of actions; a session of the owner gets
  one at once.
- On another person's device it holds for one action.
- Actions that change identities (logins, handover, deleting the household) always use it up, so each needs a fresh
  login, and mail the owner's addresses: the previous ones get the "To nie ja" link (above) where a code reaches
  them.

**Me** (`GET /v1/me`, `me` of a Session):

```json
{"personId": "…", "personName": "Ania", "deviceId": "…", "deviceName": "Pixel 9", "deviceModel": "Pixel 9 Pro",
 "owner": false, "ownerConfirmedUntil": null, "canClaimOwner": false,
 "household": HouseholdView, "environmentSwitch": false, "restoreKey": true}
```

`owner`: this device's person owns the household; `ownerConfirmedUntil`: the owner confirmation on this device (null:
none); `canClaimOwner`: the household has no owner and this person
was an owner before the rebuild; `environmentSwitch`: persons of the default household (the app's production / stage
switch); `restoreKey`: the server holds this device's restore key (false: none yet, or another phone used it up: the
app registers a new one with `POST /v1/me/restore-key/options` + `PUT /v1/me/restore-key`).

**HouseholdView:**

```json
{"householdId": "…", "name": "Dom", "createdAt": "…", "ownerPersonId": "…", "ownerName": "Bartek",
 "ownerLogins": [{"loginId": "…", "kind": "google | email", "role": "primary | backup", "email": "…", "verifiedAt": "…"}],
 "ownerTransfer": {"fromPersonId": "…", "toPersonId": "…", "toName": "Ania", "expiresAt": "…"},
 "plan": "free", "premiumUntil": null, "premiumPaidBy": null,
 "limits": {"recipes": 25, "aiTotal": 10, "aiMonthly": null, "aiMissesPerDay": 10, "devices": 10},
 "usage": {"recipes": 12, "aiTotal": 4, "aiCarried": 0, "aiThisMonth": 2, "aiCredits": 0, "aiMissesToday": 1,
           "devices": 3, "aiByPerson": [{"personId": "…", "name": "Ania", "aiThisMonth": 2, "aiTotal": 4}]}}
```

`ownerLogins`: full addresses, visible to every person. `ownerTransfer`: an open handover (null: none).
`premiumPaidBy`: always `null` until Google Play billing. Limits are effective values, `null` = no limit.
`usage.aiTotal` and `aiThisMonth` count AI recipes, readings in progress included; `aiCarried`: free AI recipes the
owner's login used in earlier households, counted against `limits.aiTotal`; `aiCredits`: extra AI recipes left;
`aiMissesToday`: within the last 24 hours; `devices`: working devices.

**Plans and limits** (2026-12-08). A household is on plan `free`, or `premium` while an entitlement covers now (from
the admin today, Google Play later). Each plan has limits the admin changes without a deployment (`GET /v1/admin/plans`);
the admin may also override a limit for one household, optionally until a time. The effective value is the override
while it holds, else the plan's; `null` means no limit. The default household has every limit overridden with "no
limit". Limits (keys as in the admin API):
- `recipes`: live recipes, sample recipes not counted. A NEW request at the limit answers 409
  `recipe_limit_reached`; a stored or automatic NEW waits (`RECIPE_LIMIT_REACHED`). AI does not read a capture while
  live recipes plus AI readings in progress reach the limit. Lowering it removes nothing.
- `aiTotal` (free: 10 in the household's whole life, `usage.aiCarried` included) and `aiMonthly` (premium: 50 per
  calendar month, Polish time): AI recipes, i.e. captures AI read into a recipe. A capture counts once, whatever
  number of steps or re-reads it takes; a reading that finds no recipe or fails does not count. AI is reserved for a
  capture before its first AI step, under a household lock, so parallel captures cannot overshoot the limit. Extra AI
  recipes from the admin (credits) are used once the plan's are used up.
- `aiMissesPerDay` (10): AI readings without a recipe within 24 hours; at the limit AI waits.
- `capturesPerDay` (100): new captures within 24 hours (429 `too_many_captures`).
- `devices` (10): working devices (Logins and sessions, "Device limit").
- `llmBudgetUsd`: a cost fuse per household and calendar month (Polish time; free 0.50 USD, premium 5 USD): Claude
  and speech-to-text costs of extraction, tagging, translation and transcriptions (admin comparisons do not count).
  A call starts only below it.

When AI may not read a capture, the heuristic result still counts; a capture without one gets `needs_attention` /
`LLM_BUDGET_EXCEEDED` or `RECIPE_LIMIT_REACHED` and is read automatically once AI is allowed again; forcing
extraction answers 409 `llm_budget_exceeded` or `recipe_limit_reached`; over the fuse new recipes are not tagged or
translated.

### GET /v1/me

**200** Me.

### PATCH /v1/me/device

The calling device's name and model. Body `{"deviceName": "Pixel 9", "deviceModel": "Pixel 9 Pro"}`, both optional.
**200** Me · **400** `invalid_request`.

### DELETE /v1/me/device

"Odłącz to urządzenie": revokes the calling device. **204**.

### DELETE /v1/me/person

"Usuń mnie z domu": the caller's person goes for good (name wiped, all its devices revoked; its recipes stay without
an author name).

- **204**.
- **409** `owner_cannot_leave`: the owner hands the household over or deletes it; `last_person`: the only person
  deletes the household instead.

### POST /v1/me/restore-key/options

**200** `{"requestJson": "…"}`: WebAuthn PublicKeyCredentialCreationOptions for `CreateRestoreCredentialRequest`
(rp `recipedealer.com`, `user.id` = the environment's host, ES256, attestation `none`, a challenge bound to the
calling device, valid 5 minutes).

### PUT /v1/me/restore-key

Body `{"credential": "<responseJson of CreateRestoreCredentialResponse>"}` (the registration response: `rawId`,
`response.clientDataJSON` and `response.attestationObject`, or `response.publicKey` as SubjectPublicKeyInfo). Stores
the calling device's restore key, replacing its previous one. **204** · **400** `invalid_restore_key` (the
`details` say why: challenge, rpId hash, not an EC P-256 key, …).

### PATCH /v1/household

Renames the household (anyone). Body `{"name": "Dom"}` (1–100 characters). **200** HouseholdView · **400**.

### DELETE /v1/household

Deletes the household (owner, confirmation used up). The owner's addresses get a mail. Since stage 8 it can be
restored for `HOUSEHOLD_RESTORE_DAYS` (30) days (`POST /v1/auth/household/restore`): its devices are paused (403
`household_deleted`, above), pairing codes and handovers end, and within minutes its originals (photos, PDFs,
screenshots from the phone; a thumbnail stays as a WebP recipe photo) and the captures that never became a recipe are
removed. Recipes, revisions, tags and recipe photos wait; after the period everything is purged for good (only the
free AI trace stays). A household without an own recipe and capture is deleted for good at once (devices 401
`device_revoked`, `reason` `household_deleted`).

- **204**.
- **403** `owner_confirmation_required`.
- **409** `default_household`, `owner_missing`.

### GET /v1/household/persons

**200** the live persons, oldest first, with their working devices:

```json
[{"personId": "…", "name": "Ania", "owner": false, "createdAt": "…",
  "devices": [{"deviceId": "…", "deviceName": "Pixel 9", "deviceModel": "…", "createdAt": "…", "lastUsedAt": "…",
               "current": true}]}]
```

`current`: the caller's device. AI use per person: `household.usage.aiByPerson` of `GET /v1/me`.

### PATCH /v1/household/persons/{personId}

Renames a person: oneself freely, another person with the owner confirmation. Body `{"name": "Ania"}` (1–50
characters). **200** the persons · **400** · **403** `owner_confirmation_required` · **404** · **409**
`owner_missing`.

### DELETE /v1/household/persons/{personId}

Removes another person (owner confirmation), like `DELETE /v1/me/person` for it.

- **204**.
- **400** `invalid_request`: the caller itself. **403** `owner_confirmation_required`. **404**.
- **409** `owner_cannot_leave`: the owner.

### PATCH /v1/household/devices/{deviceId}

Renames a device: one's own freely, another person's with the owner confirmation. Body `{"name": "Tablet"}`
(1–100 characters). **200** the persons · **400** · **403** · **404**.

### DELETE /v1/household/devices/{deviceId}

Revokes a device: one's own freely, another person's with the owner confirmation. **204**, also when already revoked
· **403** · **404**.

### POST /v1/household/pairing-codes

A pairing code of the caller's person (anyone): **201** `{"code": "ABCDE-FGHJK", "url":
"https://recipedealer.com/j#ABCDEFGHJK", "expiresAt": "…"}`. 10 characters without 0/O/1/I/L, single use, 48 hours;
a new code voids the person's previous unused one. The QR shows `url` (the code is in the fragment; `/j` tells people
who scan it with the camera to open the app). Shown only here.

### POST /v1/household/owner-confirmation

Body `{"ticket": "rt_…"}`: a ticket of one of the owner's logins. **200** `{"confirmedUntil": "…"}` · **403**
`invalid_ticket`, `owner_identity_required` (also in a household without an owner: claim it instead).

### GET /v1/household/logins

**200** the owner's live logins: `[{"loginId": "…", "kind": "google | email", "role": "primary | backup", "email":
"…", "verifiedAt": "…"}]`.

### POST /v1/household/logins

A new login of the owner (owner, confirmation used up). Body `{"ticket": "rt_…", "role": "primary | backup"}`: the
ticket of the new Google account or address. `primary` replaces the primary login, `backup` (an e-mail address only)
adds or replaces the backup. The replaced login stops working but keeps its address taken for 7 days ("To nie ja");
the same household may set it again. The login that already has the role changes nothing (no mail).

- **200** the logins.
- **400** `invalid_request`: another role, a Google account as backup.
- **403** `owner_confirmation_required`, `invalid_ticket`.
- **409** `email_has_household`: the new login belongs to another household.

### POST /v1/household/logins/{loginId}/promote

The backup address becomes the primary login (owner, confirmation used up). The previous primary becomes the backup
when it is an e-mail address (the roles swap); a Google login is retired, since the backup is e-mail only.
**200** the logins · **403** · **404** · **409** `already_primary`.

### DELETE /v1/household/logins/{loginId}

Removes the backup address (owner, confirmation used up). **204** · **403** · **404** · **409**
`primary_login_required`: the primary login is replaced, never removed.

### POST /v1/household/owner-transfer

Step one of a handover (owner, confirmation used up). Body `{"personId": "…"}`. Valid 24 hours; a new proposal
replaces an open one. **200** HouseholdView (`ownerTransfer`) · **400**: the owner itself · **403** · **404**.

### DELETE /v1/household/owner-transfer

Withdraws an open handover (the owner, no confirmation). **204** · **403** `owner_required`.

### POST /v1/household/owner-transfer/accept

Step two, on the proposed person's device: body `{"ticket": "rt_…"}` with its own login (no other household's). The
caller becomes the owner with that login as primary; the previous owner stays a person, its logins are retired (7
days to undo through the link mailed at step one).

- **200** Me.
- **403** `invalid_ticket`.
- **404** `not_found`: no open handover to the caller.
- **409** `email_has_household`.

### POST /v1/household/claim-owner

A migrated household without an owner: a person who was an owner before the rebuild (`canClaimOwner`) becomes its
owner with the ticket's login as primary. Body `{"ticket": "rt_…"}`.

- **200** Me.
- **403** `owner_claim_not_allowed`, `invalid_ticket`.
- **409** `owner_exists`, `email_has_household`.

### POST /v1/household/export

The household's data export (any device of the household, no owner confirmation, no body). The same file for every
person: the whole household. Allowed **once per 30 days per household** (shared by all its devices); another one in
that time only on request by e-mail (the admin's export below). An export that failed or was cut off does not count.

- **200** `application/zip`, `Content-Disposition: attachment; filename="recipedealer-export-<yyyyMMdd>.zip"`,
  `Cache-Control: no-store`:
  - `export.json` (`exportVersion` 1, `exportedAt`): `household` (`householdId`, `name`, `createdAt`, `plan`,
    `deletedAt` only when deleted), `logins` (as `GET /v1/household/logins`), `persons` (`personId`, `name`, `owner`,
    `createdAt`), `devices` (`deviceId`, `personId`, `deviceName`, `deviceModel`, `createdAt`, `lastUsedAt`,
    `revokedAt`), `recipes` (live ones, oldest first: `recipeId`, `createdAt`, `updatedAt`, `tags`, `urls`, `photos`
    (paths in the ZIP), `recipe` (head content) and `revisions`: all of them, oldest first, with `revisionId`,
    `parentId`, `head`, `origin`, `personId`, `personName`, `deviceId`, `captureId`, `createdAt`, `recipe`),
    `captures` (`captureId`, `receivedAt`, `personId`, `deviceId`, `sourceType`, `sourceUrl`, `share` (the capture's
    `share` object), `status`), `exports` (completed earlier exports: `startedAt`, `completedAt`, `source` `app |
    admin`, `deviceId`), `feedback` (feedback the household's persons sent from the app, oldest first: `createdAt`,
    `personId`, `deviceId`, `source` `text | voice`, `text`; added 2026-12-18, without the admin's status and note).
    Missing values are omitted.
  - `photos/<sha256>.webp` (older uploads `.jpg`): the uploaded photos the live recipes' heads show. Older revisions
    may name a `blob:` photo that no longer exists (only current photos are kept).
- **409** `export_running`: another export of the household is being written.
- **429** `export_limit_reached`: a completed export within 30 days; `nextExportAt` (ISO time) next to `error`.

## Captures

**Originals** (2026-12-08). The files a capture brought (PDFs, photos, screenshots) are kept until 7 days after its
decision (the capture is `done` and its last decision and state change are older), then removed; waiting and
failed captures keep them. The capture JSON, the recipes and their thumbnails stay (a photo shown as a thumbnail is
kept as a WebP copy first), but the capture cannot be read with AI again. The default household is left out. The
server runs this nightly at 04:30 UTC; with `ORIGINALS_CLEANUP=dry-run` it only logs what would go.

### PUT /v1/captures/{captureId}

Uploads a capture; `captureId` is generated on the phone and must equal `captureId` in the JSON. Idempotent.

- Body: `multipart/form-data` with
  - part `capture`: the capture JSON (`capture-v1.json`);
  - one part per attachment, named like that attachment's `attachments[].name`.
- Optional header `Translate-To`: ISO 639 code (`pl`; `pl-PL` and `PL` mean `pl`) a new recipe from this capture is
  translated into ("Translation of new recipes"). Stored with the capture on the first upload only.
- **201** CaptureView: stored now, processing starts.
- **200** CaptureView: already stored; the stored capture wins and the new body (and header) is ignored.
- **400** `invalid_capture`: schema errors, a missing or duplicate part, or a URL/body `captureId` mismatch.
  `details` lists every problem. The phone shows them and does not retry.
- **400** `too_many_pages` (2026-12-08): more than 10 pages in the capture, PDF pages and photos / screenshots
  together (one capture is one recipe); `details` says how many. A PDF the server cannot open counts as one page.
- **400** `invalid_request`: `Translate-To` is not a language code.
- **409** `capture_id_taken`: another household already stored a capture with this id.
- **413** `capture_too_large` (2026-12-08): the `capture` part is over 1 MiB (the largest real capture so far had
  33 KB); `payload_too_large`: a file or the request is over the upload limits.
- **429** `too_many_captures` (2026-12-08): the household sent as many captures within 24 hours as its plan allows
  (`capturesPerDay`, 100); the phone retries later.

The size, page and daily limits apply to new captures only: sending a stored capture again is always **200**.

### GET /v1/captures/{captureId}

The capture's processing state. **200** CaptureView · **404**.

### GET /v1/captures

The inbox. Query `status`: comma-separated statuses, default `needs_decision,needs_attention`.

- **200** `[CaptureView]`: at most 200, newest first.
- **400**: unknown status.

### GET /v1/captures/{captureId}/extracted/{index}

The full content of extracted recipe `index` (0-based; the `index` of `candidates` in CaptureView), so the user can
compare it with the recipe an UPDATE would change before deciding. It comes from the same processing run as
`candidates` (the newest completed, non-comparison run), in any capture state.

```json
{"index": 0, "schemaVersion": 1, "needsReview": true,
 "recipe": {"title": "…", "ingredientGroups": [ … ], "stepGroups": [ … ], …},
 "provenance": {"title": "llm", "ingredients": "llm", …}}
```

- `recipe`: `$defs/recipe` of the capture contract version `schemaVersion`.
- `provenance`: where each field came from, a stage name per field (e.g. `jsonLd`, `heuristic`, `llm`, `user`).

Responses:

- **200** the object above.
- **404** `not_found`: the capture does not exist (or belongs to another household), processing has not finished
  yet, or the run has no recipe `index`.

### PUT /v1/captures/{captureId}/extracted/{index}/resolution

The user's decision for candidate `index` (0-based). Idempotent. Allowed before processing finishes: the decision is
stored and applied when the candidate exists.

Processing decides NEW by itself (in the name of the capture's device, without tags) for a candidate without a
decision that matches no live recipe: no shared identity key (canonical URL, JSON-LD id), and nothing that
`GET /v1/recipes/candidates` would list for its title and, with a single candidate, the capture's URL. A capture
whose candidates are all decided goes to `done`; `needs_decision` means a real choice is left. A NEW without `tags`
answers `processing` while the new recipe is tagged (see "Tagging of new recipes"); poll until `done`.

Body is one of:

- `{"action": "NEW", "tags": ["meal:dinner"]}`: a new recipe; `tags` is optional.
- `{"action": "UPDATE", "recipeId": "…"}`: becomes a revision of that recipe. A revision never moves a head the user
  wrote; it then stays a proposal.

Responses:

- **200** CaptureView.
- **400** `invalid_request`: bad index, `action` or `recipeId` combination, or tags with UPDATE.
- **400** `unknown_tag`.
- **404**: the capture does not exist, or processing finished without candidate `index`.
- **409** `already_resolved`: a different decision was already stored.
- **409** `recipe_gone`: the UPDATE target does not exist or was deleted.
- **409** `recipe_limit_reached`: NEW, and the household has as many live recipes as its limit (`household.limits.recipes`
  in `GET /v1/me`).

### POST /v1/captures/{captureId}/llm-extraction

Tries a capture again whose automatic extraction failed (the app's "Try again" in the inbox): the extraction
cascade from the first LLM step (Claude Haiku). No body. Since 2026-12-08 only for a capture in `needs_attention`
with reason `PROCESSING_FAILED`, `LLM_UNAVAILABLE`, `LLM_REQUEST_REJECTED` or `LLM_BUDGET_EXCEEDED`, at most twice
per capture (each accepted try counts); a re-read of any other capture is the admin's
(`POST /v1/admin/llm-extractions`, no limit).

The result takes the normal path: a capture that already updated a recipe updates it again (a new revision; it never
moves a head the user wrote, it then stays a proposal); a stored decision is applied; otherwise the user decides. If
no LLM step finds a complete recipe for a capture that was already applied, nothing changes. LLM answers carry no
photos: the result keeps the page photo the phone found, else the photos of the recipe's head.

- **202** CaptureView, now `processing`.
- **404** `not_found`.
- **409** `extraction_in_progress`: the capture is being processed (a job is queued or running).
- **409** `not_retryable`: the capture's reading did not fail (any other state or reason).
- **409** `retry_limit_reached`: tried again twice already.
- **409** `no_llm_input`: the capture has no attachment or text an LLM could read.
- **409** `llm_budget_exceeded`: AI may not read it now: AI recipes of the plan used up, too many readings without a
  recipe in 24 hours, or the monthly cost fuse (Households, "Plans and limits"; `details` says which).
- **409** `recipe_limit_reached`: the household has no room for a new recipe and the capture is not applied to one yet.
- **503** `llm_unavailable`: the server has no Claude API key.

### DELETE /v1/captures/{captureId}

Deletes a capture that never became a recipe, e.g. a photo of an invoice shared by mistake: the capture, its
attachments, processing runs and stored decisions, and the blobs nothing else uses. Cannot be undone. Any device of
the household may delete it.

- **204**.
- **404** `not_found`: also when it was deleted already.
- **409** `capture_applied`: the capture created or updated a recipe; delete the recipe instead.
- **409** `extraction_in_progress`: the capture is being processed (a job is queued or running).

## Recipes

### GET /v1/recipes/candidates

Possible existing matches for a new capture; the client uses them before asking NEW or UPDATE. Query: `title`
and/or `url` (both optional).

**200** `[{recipeId, title, score, matchReason, sourceSummary, thumbnailBlob, thumbnailKind, updatedAt}]`, at most 10:

- exact normalized canonical URL first, with `matchReason` `URL` and `score` 1.0;
- then similar titles (trigram similarity), with `matchReason` `TITLE`.

### GET /v1/recipes

Sync feed for the offline cache. Query parameters:

- `updatedSince` (ISO time): only for the first page of an incremental sync without a cursor.
- `cursor`: from the previous page.
- `limit`: default 100, clamped to 1–500.

**200** `{items, nextCursor, hasMore}`. Each item is one of:

- a live recipe: `{recipeId, updatedAt, deleted: false, headRevisionId, needsReview, recipe, sourceSummary,
  thumbnailBlob, thumbnailKind, tags}` (`thumbnailKind` as in RecipeView), plus `sample: true` for a recipe of the sample pack;
- a tombstone: `{recipeId, updatedAt, deleted: true}`, or `{recipeId, updatedAt, deleted: false, mergedInto}`.
  Content fields are omitted.

Items are ordered by `updatedAt`, then `recipeId`. Keep `nextCursor` for the next sync, and ask again at once while
`hasMore` is true. Changes from transactions still open on the server come in a later sync, so the cursor never
skips them. **400** `invalid_request`: bad cursor.

### GET /v1/recipes/search

Query `q`: matches titles and ingredients, tolerating missing Polish diacritics and typos.

**200** `[{recipeId, title, score, sourceSummary, thumbnailBlob, thumbnailKind, updatedAt}]`: best first, at most 30,
live recipes only; `thumbnailKind` `null` without a thumbnail.

### GET /v1/recipes/{recipeId}

The head revision.

- **200** RecipeView with `ETag: "<headRevisionId>"`.
- **304** when `If-None-Match` matches the head.
- **404**.
- **410** `recipe_deleted` / `recipe_merged`; for a merge, `details` names the target.

### GET /v1/recipes/{recipeId}/revisions

All revisions, newest first:

```json
[{"revisionId": "…", "parentId": "…", "head": true, "origin": "MACHINE | USER", "needsReview": false,
  "runId": "…", "captureId": "…", "userName": "Ania", "contentHash": "…", "createdAt": "…", "recipe": { … }}]
```

Fields without a value (`parentId`, `runId`, `captureId`, `userName`) are omitted. A non-head revision newer than the
head is a proposal: a machine update the user has not accepted. **200** · **404**.

### GET /v1/recipes/{recipeId}/extraction-stats

Extraction usage of the recipe ("Statystyki dla nerdów"): every processing run of the captures behind the recipe
(the captures of its revisions and decisions), including rejected cascade steps, forced runs and admin comparisons,
and the translation and tagging of the new recipe (steps `translation`, `tagging`). Heuristic runs are listed with zero usage. Totals are computed
from the runs on every request.

```json
{
  "recipeId": "…",
  "totals": {"runs": 3, "llmRuns": 2, "inputTokens": 2100, "cacheCreationInputTokens": 0,
             "cacheReadInputTokens": 1000, "outputTokens": 350, "costUsd": 0.007135},
  "models": [{"model": "claude-haiku-5-5", "runs": 1, "inputTokens": 100, "cacheCreationInputTokens": 0,
              "cacheReadInputTokens": 0, "outputTokens": 50, "costUsd": 0.000035}],
  "runs": [{"runId": "…", "captureId": "…", "startedAt": "…", "finishedAt": "…",
            "extractor": "passthrough | claude", "extractorVersion": "1 | claude-haiku-5-5/p5 | claude-haiku-5-5/t2 | claude-haiku-5-5/r2",
            "step": "heuristic | haiku | sonnet | translation | tagging", "purpose": "pipeline | forced | comparison",
            "model": "claude-haiku-5-5 | null",
            "status": "succeeded | rejected | awaiting_extraction | failed | running | skipped",
            "applied": false, "validationErrors": ["no_steps"], "errorType": "overloaded_error | null",
            "stopReason": "end_turn | max_tokens | refusal | null", "inputTokens": 100,
            "cacheCreationInputTokens": 0, "cacheReadInputTokens": 0, "outputTokens": 50, "latencyMs": 2100,
            "costUsd": 0.000035}]
}
```

- `runs`: oldest first. `applied`: the run's result became a revision of this recipe. `status` `rejected`: the run
  failed validation (`validationErrors`), the next step ran. `failed`: the call failed (`errorType`), e.g. a transient
  error that was retried.
- Step `tagging`: `applied` = tags were assigned; `status` `skipped` = no call was made or its tags were not assigned
  (`errorType` `recipe_tagged_or_gone`: the user tagged the recipe first, `empty_catalog`, `recipe_gone`); `failed` =
  the call or its answer failed (`errorType`, e.g. `overloaded_error`, `invalid_output`, `refusal:<category>`).
- Step `translation`: `applied` = the translation became a revision; `skipped` (`errorType` `already_in_target`: the
  model found the recipe already in the target language, `edited_by_user`, `recipe_changed`, `recipe_gone`); `failed`
  as for tagging (`invalid_output` also for an answer that changed the structure).
- `costUsd`: computed with the prices configured when the run finished; `null` in a run for a model without a price
  (counted as 0 in sums). `latencyMs` is `null` for heuristic runs.

**200** · **404** (also for a deleted or merged recipe).

### POST /v1/recipes/{recipeId}/revisions

Saves an edit as a USER revision. Headers:

- `Lock-Id`: the active edit lease from `POST …/lock`;
- `If-Match: "<headRevisionId>"`: the head the editor started from.

Body: the recipe object.

Success:

- **201** RecipeView with a new `ETag`: a new head; the lock is released. This includes unchanged content over a head
  that `needsReview`: it is saved as USER and confirms the head.
- **200** RecipeView: the content equals the head; nothing is stored.

Errors:

- **400** `invalid_recipe`: schema errors in `details`.
- **400** `recipe_too_large` (2026-12-08): a title over 200 characters, over 200 ingredients or 100 steps, or over
  64 KiB of text (all string values, UTF-8); `details` says which. Only the first entry of `images` is kept (the only
  one shown), further ones are dropped.
- **400** `unknown_photo`: `images` names a `blob:<sha256>` that is not a photo uploaded with `POST /v1/blobs`.
- **404**.
- **409** `lock_required`: no `Lock-Id`.
- **409** `lock_expired`: the lease is missing or expired.
- **409** `locked` with `{"error": "locked", "lockedBy", "expiresAt"}`: someone else holds the lease.
- **410** `recipe_gone`.
- **412** `head_changed`: the head moved since the editor opened it.
- **428** `if_match_required`.

### DELETE /v1/recipes/{recipeId}

Permanent delete. The recipe becomes a tombstone in the sync feed and its URL and JSON-LD keys are freed for new
recipes at once; a few minutes later everything else goes for good (revisions, tags, the captures it came from with
their files and photos). Only the tombstone stays, so other devices still learn about the delete; its revisions list
is then empty. Needs `Lock-Id`; `If-Match` is optional and checked when present.

- **204**, also when the recipe was already deleted.
- **404**.
- **409** `lock_required` / `lock_expired` / `locked`.
- **412** `head_changed`.

## Edit lock

A 5-minute lease per recipe: acquire it when the editor opens, heartbeat every 2 minutes, release it on cancel.
Saving a revision consumes it.

### POST /v1/recipes/{recipeId}/lock

Takes the 5-minute edit lease. The device that holds the active lease gets a new one (a new `lockId`; the old one
stops working): an app killed in the editor never released it.

- **201** `{lockId, expiresAt}`.
- **404**.
- **409** `{"error": "locked", "lockedBy": "Ania (Pixel 9)", "expiresAt": "…"}`.
- **410** `recipe_gone`.

### PUT /v1/recipes/{recipeId}/lock/{lockId}

Heartbeat; extends the lease by 5 minutes.

- **200** `{lockId, expiresAt}`.
- **409** `lock_expired` / `locked`.

### DELETE /v1/recipes/{recipeId}/lock/{lockId}

Releases the lease. **204**, also when it had already expired.

## Tags

Tag ids are `category:tag` (e.g. `meal:breakfast`). Assigning tags is not recipe content: no lock and no revision,
but the recipe comes again in the sync feed with its new `tags`. Renaming, moving or deleting a tag in use does the
same for every recipe that has it.

### GET /v1/tags

**200** the tag catalog, with `recipeCount` per tag (live recipes).

### POST /v1/tags/categories

Body `{"name"?, "title", "position"?}`: `name` is derived from the title when missing; `position` is 0-based, the
end by default.

- **200** the whole catalog.
- **400** `invalid_request`.
- **409** `tag_exists`.

### PATCH /v1/tags/categories/{category}

Body `{"name"?, "title"?, "position"?}`; missing fields stay unchanged. A rename changes the ids of all its tags.

- **200** the catalog.
- **400**.
- **404** `not_found`.
- **409** `tag_exists`.

### DELETE /v1/tags/categories/{category}

Deletes the category with its tags and removes them from recipes. **200** the catalog · **404**.

### POST /v1/tags/categories/{category}/tags

Body `{"name"?, "title", "position"?}`.

- **200** the catalog.
- **400**.
- **404**: unknown category.
- **409** `tag_exists`.

### PATCH /v1/tags/categories/{category}/tags/{tag}

Body `{"name"?, "title"?, "category"?, "position"?}`. `category` moves the tag to another category; `position` is
then its place there.

- **200** the catalog.
- **400**.
- **404**.
- **409** `tag_exists`.

### DELETE /v1/tags/categories/{category}/tags/{tag}

Deletes the tag and removes it from recipes. **200** the catalog · **404**.

### PUT /v1/recipes/{recipeId}/tags

Body `{"tags": ["meal:dinner", …]}` replaces the recipe's tags.

- **200** `{"tags": […]}`, in catalog order.
- **400** `unknown_tag`.
- **404**.
- **410** `recipe_gone`.

### POST /v1/recipes/{recipeId}/dish-image/report

Reports the AI sketch the recipe shows now (`thumbnailKind` `generated`): "Report illustration" in the app (Google
Play's policy for AI-generated content). Body optional: `{"comment": "…"}` (at most 500 characters; blank = none).
The report changes nothing by itself: the server stores it, mails the admin (at most 20 mails a day) and lists it
first in the dashboard until the admin resolves it, regenerates or blocks the key. Added 2026-12-15: an older backend
answers 404 without the `not_found` code.

- **202** also when the device already has an open report of that sketch (nothing new is stored).
- **400** `invalid_request` comment too long.
- **404** `not_found` recipe of another household, deleted or merged.
- **409** `no_dish_image` the recipe does not show a sketch (a photo, or no thumbnail).
- **429** `too_many_reports` more than 5 reports of the device or 20 of the household within 24 h.

## Blobs and health

### POST /v1/blobs

Uploads a recipe photo from the phone (gallery or camera). Body: `multipart/form-data` with part `image` (JPEG, PNG
or WebP; at most 25 MiB). The server re-encodes it as WebP of at most 1280 px on the longer edge, whatever was sent
(EXIF orientation is not applied: the app sends the photo upright). The recipe shows it once an edit
(`POST /v1/recipes/{recipeId}/revisions`) sets `images[0]` to `ref`, or a capture carries `ref` in `recipe.images[0]`
(manual entry, a corrected preview): the recipe made from it gets that photo. It then is the recipe's
`thumbnailBlob`.

Only current photos are kept (every night, and after a purge): a photo no live recipe shows and no capture still
waiting for a decision needs is deleted for good: a replaced photo at once, one nothing ever named after 7 days. A
revision restored from the history comes back without its deleted photo (the `blob:` entry is left out instead of
**400** `unknown_photo`). Photos the server stores itself (from web pages, PDFs, dish cut-outs) are WebP of at most
1280 px too.

- **201** `{"blob": "<sha256>", "ref": "blob:<sha256>", "width": 1280, "height": 960, "sizeBytes": 85678}`.
- **400** `invalid_image`: not a readable image. **400** `invalid_request`: no part `image`.
- **413** `payload_too_large`.

A revision whose `images` contain a `blob:` entry that is not a photo uploaded in the caller's household answers
**400** `unknown_photo`.

### GET /v1/blobs/{sha256}

A capture body or attachment, a photo found in one, an uploaded photo or a recipe thumbnail of the caller's
household, by its SHA-256 (e.g. `thumbnailBlob`). Another household's blob answers 404.

- **200** the content, with its media type (the attachment's; `image/webp` for photos the server stored, older ones
  `image/jpeg`; `application/json` for a capture body) and
  `Cache-Control: private, max-age=31536000, immutable`.
- **304** with `If-None-Match`.
- **404**.

### POST /v1/transcriptions

Speech-to-text of a social video's audio (Instagram / Facebook reel, a TikTok video without subtitles), so a recipe that is only spoken reaches the
capture: the app puts the text into `raw.text` next to the post's caption before the upload. Also used for a recipe
the user dictates in the app ("Podyktuj przepis", app 2026-12-02): the recording (AAC in MP4, `language` = the
device's language) is transcribed, and the app uploads a TEXT capture with only `raw.text`
(`Recipe dictated by the user (automatic transcript):` + the text), which the LLM cascade structures. Body:
`multipart/form-data` with part `audio` (`audio/*`, e.g. `audio/mp4` AAC; `video/mp4` and `video/webm` are accepted
too; at most 15 MB) and optional form field `language` (ISO 639-1 hint, e.g. `pl`; without it the model detects
the language). The provider is Mistral (Voxtral); neither the audio nor the text is stored, only the usage and its
cost, which count towards the household's monthly cost fuse (`llmBudgetUsd`) like Claude calls.

- **200** `{"text": "…", "language": "pl", "audioSeconds": 25.8}`; `language` and `audioSeconds` may be null
  (the provider does not always say).
- **400** `invalid_request`: no part `audio`, an empty one, a type that is not audio, a malformed `language`.
- **413** `audio_too_large` (over 15 MB), `payload_too_large` (over the upload limits).
- **422** `transcription_rejected`: the provider could not transcribe this audio (format, length).
- **429** `llm_budget_exceeded`: the household's monthly cost fuse is used up.
- **503** `transcription_unavailable`: no API key configured, the provider is down, overloaded or timed out (90 s).

### GET /v1/health

**200** `{"status": "ok"}`. It needs a valid token, so the app uses it to check both the base URL and the token.

### GET /v1/client-config

Switches the app reads before a capture. **No token needed** (the preview mode has none; a token sent along is
ignored, also an invalid one).

**200** `{"socialVideoMedia": true, "crashReports": true, "feedback": false}`. `socialVideoMedia` false (admin switch `PATCH
/v1/admin/client-settings`, for a Google Play objection): for social video links the app keeps only the post's
caption and title and reads no audio, video or subtitles of the video (no `POST /v1/transcriptions`).
`crashReports` false (admin switch `crashReportsDisabled`; added 2026-12-15, missing in older backends = `true`):
the app sends no crash reports and does not ask for consent. An app that cannot reach this endpoint, or an older
backend (404), keeps the last value it got, `true` when it never got one. `feedback` true (admin switch
`feedbackEnabled`, off by default; added 2026-12-18): the app offers "Send feedback" (`POST /v1/feedback`); missing
in older backends = `false`, and an app that never got a value keeps the button hidden.

### POST /v1/diagnostics/crash-reports

A crash report of the app, sent only with the user's consent (plan: `docs/crash-reporting.md` in the meta-repo).
**No token needed**: with a valid device token the report belongs to that device and its household; without one
(preview mode, before a login) or with an unknown, revoked or paused token it is stored anonymously, **never 401**.
One report per request, JSON body of at most 1.5 MiB:

```json
{"kind": "crash", "occurredAt": "2026-12-15T10:15:30Z", "appVersion": "2.8.0", "versionCode": 58,
 "buildType": "release", "androidSdk": 35, "deviceManufacturer": "Google", "deviceModel": "Pixel 9",
 "appLanguage": "pl", "foreground": true, "thread": "main", "exceptionClass": "java.lang.IllegalStateException",
 "stackTrace": "…", "anrTrace": null, "nativeTombstone": null, "exitDescription": null,
 "context": {"screen": "recipe/{id}/edit?revision={revision}", "recipeId": "…",
             "captures": [{"captureId": "…", "sourceType": "WEB", "sourceUrl": "https://…", "sourceMimeType": null,
                           "sourceSize": null, "stage": "web"}]}}
```

- Required: `kind`, `occurredAt` (ISO 8601 instant), `appVersion`, `versionCode` (integer), `buildType`,
  `androidSdk` (integer), `deviceManufacturer`, `deviceModel`. Everything else optional (`null` or omitted).
- `kind`: `crash | anr | native_crash | low_memory`; an unknown value is stored as `other` (newer apps).
- `nativeTombstone`: base64 of the Tombstone protobuf (Android 12+); from app 2.8.2 the protobuf is gzipped first
  (base64 starting with `H4sI`), older apps send it raw. The server stores it as sent.
- Limits in UTF-8 bytes: `stackTrace` 64 KiB, `anrTrace` 256 KiB, `nativeTombstone` 1 MiB, `exitDescription`
  1 KiB, `context.captures` at most 3 entries, `sourceUrl` 2 KiB. Unknown `context` keys are dropped.
- **202** no body: stored, or dropped silently (admin switch `crashReportsDisabled` on; the shared limit of 500
  anonymous reports within 24 h reached).
- **400** `invalid_request`: not JSON, a required field missing, a wrong type or a field over its limit (the app
  drops the report).
- **413** `crash_report_too_large`: the body is over 1.5 MiB (checked before parsing; the app drops the report).
- **429** `too_many_requests`: 50 reports per device within 24 h, or 20 anonymous reports per client address (IPv6:
  per /64) within an hour (the app keeps the report for later).

Kept 90 days; removing the device, its person or its household deletes them at once.

### POST /v1/feedback

Feedback from the app (plan: `docs/feedback.md` in the meta-repo), typed or spoken. Spoken feedback is turned into
text on the phone first (`POST /v1/transcriptions`, the user can correct it); this endpoint takes **text only**,
never audio. Any device of a household; the feedback belongs to the token's household, person and device (ids in
the body are ignored). JSON body:

```json
{"text": "…", "source": "voice", "audioSeconds": 41.2, "appVersion": "2.9.0", "versionCode": 23,
 "buildType": "release", "language": "pl", "origin": "menu"}
```

- `text` required, stripped, 1 to 4000 characters. Everything else optional: `source` `text | voice` (default
  `text`), `audioSeconds` (the recording's length, kept only for `voice`), `appVersion`, `versionCode`, `buildType`,
  `language` (the app's language), `origin` `settings | menu` (where it was opened).
- **201** `{"feedbackId": "…"}`.
- **400** `invalid_request`: empty or too long `text`, an unknown `source` / `origin`, a negative `audioSeconds`.
- **403** `feedback_disabled`: the admin switch `feedbackEnabled` is off (the app hides the button once it reads
  `GET /v1/client-config`).
- **429** `feedback_limit_reached`: 20 per device within 24 h.

Kept 180 days; deleting the person or the household deletes it at once (revoking a device does not). Read by the
admin in the dashboard (`GET /v1/admin/feedback`).

## Admin

HTTP Basic with the admin credentials; see Conventions for the rate limit.

### POST /v1/admin/enrollments

A device without a login, beyond the device limit. Body `{"personName": "Ania", "deviceName": "Pixel 9",
"householdId": "…"}` (a new person of that household, or of the default household without `householdId`) or
`{"personId": "…", "deviceName": "Tablet"}` (another device of a live person). Names: person 1–50, device 1–100
characters.

- **201** `{token, personId, deviceId}`. The token is shown only this once.
- **400** `invalid_request`: both or none of `personId` / `personName`.
- **404**: unknown or deleted household or person.

### GET /v1/admin/households

**200** all households, oldest first, also deleted ones:

```json
[{"householdId": "…", "name": "Dom", "plan": "free", "premiumUntil": null,
  "limits": {"recipes": {"value": 25, "source": "plan", "overrideUntil": null}, "aiTotal": {…}, "aiMonthly": {…},
             "capturesPerDay": {…}, "aiMissesPerDay": {…}, "devices": {…}, "llmBudgetUsd": {…}},
  "usage": UsageView, "ownerPersonId": "…", "ownerName": "Bartek",
  "ownerLogins": ["bartek@example.org (email, primary)"], "persons": 3, "devices": 4, "captures": 30,
  "createdAt": "…", "deletedAt": null, "purgeAfter": null, "tester": false}]
```

Changed 2026-12-08 (was `recipeLimit`, `llmBudgetUsd`, `llmSpentUsd`, `devices`, `recipes`): `limits` holds the
effective value of every limit (`null` = no limit), `source` `plan | override`, `overrideUntil` the end of an
override (`null`: none or no end). UsageView as in `GET /v1/admin/households/{householdId}/limits`. `ownerName`
`null`: no owner (migrated and not claimed yet, or created by the admin); `persons` counts live persons, `devices`
working devices. `purgeAfter`: a deleted household is restorable until then and purged after it. `tester` (since
2026-12-27): the admin marked it as a household of Google Play's testers, so measurements can leave it out; never sent
to the app, no effect on limits or behaviour.

### PATCH /v1/admin/households/{householdId}

Renames a household or marks it as a tester's. Body `{"name": "Dom", "tester": true}`, each optional (a missing one
stays; `tester` since 2026-12-27). Limits:
`PATCH /v1/admin/households/{householdId}/limits` (since 2026-12-08; `recipeLimit` and `llmBudgetUsd` are ignored here).

- **200** the household, as in `GET /v1/admin/households`.
- **400** `invalid_request`: a name of 0 or over 100 characters, `tester` not a boolean.
- **404**.

### POST /v1/admin/households

Creates a household without persons and without an owner, also beyond `MAX_HOUSEHOLDS`, with the template for new
households
(`GET /v1/admin/plans`, `template`). Body `{"name": "Znajomi", "limits": {"recipes": {"value": 60, "until": null}}}`:
`name` required; `limits` optional, overrides on top of the template as in
`PATCH /v1/admin/households/{householdId}/limits`. Its devices come from admin enrollments; owner actions answer
409 `owner_missing` (households of the app are founded with a login, `POST /v1/auth/sessions`).

- **201** the household, as in `GET /v1/admin/households`.
- **400** `invalid_request`.

### DELETE /v1/admin/households/{householdId}

Deletes a household as `DELETE /v1/household` by its owner (restorable for the restore period, an empty one for good
at once; recorded in `admin_action`). **204**, also when already deleted and not yet purged · **404** (also once
purged) · **409** `default_household`.

### POST /v1/admin/households/{householdId}/restore

Restores a deleted household within its restore period (as the owner's restore, without devices or a fresh start;
recorded). **200** the household, as in `GET /v1/admin/households` · **404** · **409** `household_not_deleted`,
`restore_period_over`.

### POST /v1/admin/households/{householdId}/login-code

Mails a login code to the owner's address when they lost the app and their Google account. Body
`{"address": "primary" | "backup"}`: only an address that logs in with an e-mail code (recorded; the address's code
limits apply). **202** · **400** · **404** · **409** `no_code_address` · **429** `too_many_requests`.

### POST /v1/admin/households/{householdId}/purge

Deletes a household for good now, on the owner's request (also a live one: deleted first; devices revoked; recorded;
the owner's addresses get a mail). Purged at once, or by the purge poller within minutes when a job of its captures is
running. **204** · **404** · **409** `default_household`.

### GET /v1/admin/households/{householdId}/export

The same ZIP as `POST /v1/household/export`, for requests by e-mail: no limit, not counted against the household's
limit, recorded (`exports`, `source: admin`). Also for a household deleted within its restore period. **200**
`application/zip` (`filename="recipedealer-export-<householdId>-<yyyyMMdd>.zip"`) · **404**.

### GET /v1/admin/plans

Plans, the template for new households and their change history (2026-12-08):

```json
{"plans": {"free": {"recipes": 25, "aiTotal": 10, "aiMonthly": null, "capturesPerDay": 100, "aiMissesPerDay": 10,
                    "devices": 10, "llmBudgetUsd": 0.50},
           "premium": {"recipes": 1000, "aiTotal": null, "aiMonthly": 50, …, "llmBudgetUsd": 5.00}},
 "template": {"recipes": {"value": 40, "until": null}, "llmBudgetUsd": {"value": 1.00, "until": null}},
 "changes": [Change]}
```

Limit keys: `recipes`, `aiTotal`, `aiMonthly`, `capturesPerDay`, `aiMissesPerDay`, `devices`, `llmBudgetUsd` (meaning:
Households, "Plans and limits"); `null` = no limit. `template`: overrides every new household gets (created in the app
or by the admin); keys not in it follow the plan. Change: `{"changeId": "…", "scope": "plan | household | template",
"plan": "free", "householdId": null, "limit": "recipes", "oldValue": "25", "newValue": "unlimited", "oldUntil": null,
"newUntil": null, "changedBy": "admin", "changedAt": "…"}`; values as text: a number, `unlimited`, or `null` (not set:
the plan's value); newest 200 changes of plans and the template.

### PATCH /v1/admin/plans/{plan}

Changes limits of plan `free` or `premium` for every household on it, at once. Body: limit keys with a number or
`null` (no limit), e.g. `{"aiTotal": 15, "llmBudgetUsd": 0.75}`; missing keys stay. Counts are whole numbers ≥ 0,
`llmBudgetUsd` is rounded to cents. Every change is recorded.

- **200** as `GET /v1/admin/plans`.
- **400** `invalid_request`: an unknown plan or key, a value that is not a number ≥ 0 or `null`.

### PATCH /v1/admin/limit-template

Changes the template for new households (existing households keep theirs). Body: limit keys with
`{"value": number | null, "until": "2027-03-31T22:00:00Z" | null}` (`value` `null` = no limit, `until` `null` = no
end), or `null` to drop the key from the template.

- **200** as `GET /v1/admin/plans`.
- **400** `invalid_request`.

### GET /v1/admin/households/{householdId}/limits

A household's plan, limits, usage, premium, extra AI recipes and change history:

```json
{"householdId": "…", "plan": "free", "premiumUntil": null,
 "limits": [{"limit": "recipes", "value": 40, "source": "override", "overrideUntil": null, "planValue": 25,
             "override": {"value": 40, "until": null}}],
 "usage": {"recipes": 12, "aiTotal": 4, "aiThisMonth": 2, "aiReserved": 0, "aiCredits": 0, "aiMissesToday": 1,
           "capturesToday": 3, "devices": 2, "llmSpentUsd": 0.0123},
 "aiByPerson": [{"personId": "…", "name": "Ania", "aiThisMonth": 2, "aiTotal": 4}],
 "entitlements": [{"entitlementId": "…", "plan": "premium", "source": "admin", "startsAt": "…", "endsAt": null,
                   "state": "active | revoked", "note": "tester", "createdBy": "admin", "createdAt": "…"}],
 "grants": [{"grantId": "…", "amount": 5, "source": "admin", "note": "…", "createdBy": "admin", "createdAt": "…"}],
 "changes": [Change]}
```

`limits`: every limit, effective `value` (`null` = no limit), `source` `plan | override`, the plan's value and the
household's override as set (`null` without one; an expired one is shown, `source` is then `plan`). Usage (UsageView):
`aiTotal`, `aiThisMonth` AI recipes (reserved ones included; month in Polish time), `aiReserved` readings in
progress, `aiCredits` extra AI recipes left, `aiMissesToday` and `capturesToday` within 24 hours, `devices` working
devices, `llmSpentUsd` this month's AI costs. `name` is `null` for a person who left.

- **200** · **404**.

### PATCH /v1/admin/households/{householdId}/limits

Sets or removes overrides of a household. Body: limit keys with `{"value": number | null, "until": ISO time | null}`
(`value` `null` = no limit; after `until` the plan's value applies again), or `null` to remove the override; missing
keys stay. Every change is recorded. A lower recipe limit removes nothing.

- **200** as `GET /v1/admin/households/{householdId}/limits`.
- **400** `invalid_request`: an unknown key, a bad value or time.
- **404**.

### POST /v1/admin/households/{householdId}/entitlements

Gives the household premium (e.g. a tester). Body (optional) `{"endsAt": "2027-03-31T22:00:00Z", "note": "tester"}`;
without `endsAt` it has no end. The household is on premium while any active entitlement covers now.

- **201** as `GET /v1/admin/households/{householdId}/limits`.
- **400** `invalid_request`: `endsAt` not in the future or not an ISO time, a note over 500 characters.
- **404**.

### DELETE /v1/admin/households/{householdId}/entitlements/{entitlementId}

Revokes an active entitlement the admin gave (Google Play ones follow Google Play). **204** · **404** (unknown,
already revoked, of another household, or from Google Play).

### POST /v1/admin/households/{householdId}/ai-grants

Extra AI recipes for the household, used once the plan's are used up. Body `{"amount": 5, "note": "…"}` (`amount` a
whole number 1–10000, `note` optional, at most 500 characters).

- **201** as `GET /v1/admin/households/{householdId}/limits`.
- **400** `invalid_request` · **404**.

### GET /v1/admin/alarms

**200** `[{"alarmId": "…", "kind": "hanging_ai_reservation | login_traffic | anthropic_credit", "householdId": "… | null",
"captureId": "… | null", "message": "…", "createdAt": "…", "resolvedAt": null}]`, open ones first, then newest, at
most 200. Kinds:
- `hanging_ai_reservation`: an AI reading was reserved over 30 minutes ago with no job running; the server released
  it and set the capture to `needs_attention` / `PROCESSING_FAILED`.
- `login_traffic` (no household or capture): unusually many login e-mails (100) or wrong e-mail codes (200) within
  an hour on the whole server, at most one alarm of each per hour; consider the e-mail login switch
  (`PATCH /v1/admin/login-settings`).
- `anthropic_credit` (no household or capture; since 2026-12-27): Claude refuses every request because the credit is
  used up or a spend limit is reached. At most one open; also mailed to `ADMIN_ALARM_MAIL_TO` (at the start, once a
  day while open, at the end). The server tries a minimal request every 15 minutes and resolves the alarm once Claude
  answers; captures that failed meanwhile (`LLM_UNAVAILABLE`) are read again only with
  `POST /v1/admin/llm-extractions`.

### POST /v1/admin/alarms/{alarmId}/resolve

Marks an alarm resolved. **204** · **404**.

### GET /v1/admin/devices

**200** `[{deviceId, deviceName, deviceModel, personId, personName, householdId, createdAt, lastUsedAt,
revokedAt}]`: devices of live persons of all households, revoked ones included (`revokedAt` set).

### PATCH /v1/admin/devices/{deviceId}

Renames a device. Body `{"deviceName": "Pixel 9"}` (1–100 characters; names need not be unique).

- **200** the device, as in `GET /v1/admin/devices`.
- **400** `invalid_request` · **404**.

### DELETE /v1/admin/devices/{deviceId}

Revokes the device (its token answers 401 `device_revoked`). **204** · **404**.

### DELETE /v1/admin/persons/{personId}

Removes a person for good, as `DELETE /v1/me/person` (name wiped, devices revoked, edit locks and its pairing code
dropped; its captures and revisions stay without an author name).

- **204**, also when already removed.
- **404**.
- **409** `owner_cannot_leave`: the owner of its household (the admin assigns no logins or owners).

### POST /v1/admin/test-tickets

The stage test path (only with `AUTH_TEST_TICKETS`, off in production). Body `{"email": "x@test.recipedealer.com"}`.

- **200** Ticket, as after an e-mail code, without a mail.
- **403** `not_test_address`: not an address of the test domain.
- **404**: test tickets are off.

### GET /v1/admin/login-settings

**200** `{"emailLoginDisabled": false, "reviewLoginEnabled": false, "reviewLoginConfigured": true}`.
`reviewLoginConfigured`: the reviewers' address and code are set (`AUTH_REVIEW_EMAIL`, `AUTH_REVIEW_CODE`).

### PATCH /v1/admin/login-settings

Body with one or both switches; a missing one stays. **200** · **400** (neither present).

- `emailLoginDisabled`: the emergency switch for e-mail codes (e.g. a flood of code mails). While on,
  `POST /v1/auth/email/start` answers 503 `email_login_disabled`; Google and pairing codes keep working.
- `reviewLoginEnabled`: the Google Play reviewers' address logs in with its fixed code (see `POST
  /v1/auth/email/verify`). Off by default.

### GET /v1/admin/client-settings

**200** `{"socialVideoMediaDisabled": false, "crashReportsDisabled": false, "feedbackEnabled": false}`.

### PATCH /v1/admin/client-settings

Switches for the app (`GET /v1/client-config` `socialVideoMedia` / `crashReports` are their negations, `feedback`
equals `feedbackEnabled`). Changes the fields present in the body, e.g. `{"socialVideoMediaDisabled": true}` or
`{"feedbackEnabled": true}`. `socialVideoMediaDisabled`: apps pick it up at their next social video capture.
`crashReportsDisabled`: crash reports are dropped (202) and apps stop sending them and asking for consent.
`feedbackEnabled`: apps show "Send feedback" and `POST /v1/feedback` accepts it (off: 403 `feedback_disabled`).
**200** the settings · **400** when no field is present.

### GET /v1/admin/crash-reports/groups

Crash reports grouped by `buildType`, `versionCode` and `fingerprint` (SHA-256 of the kind and the deepest cause's
class and first 5 frames without lines; ANR: the main thread's frames; else the kind and the exit description).
Query `since` (ISO instant, default 30 days ago), `buildType` (default `release`, `all` for every build), `limit`
(default 200, at most 500).

**200** `[{"buildType": "release", "versionCode": 58, "appVersion": "2.8.0", "fingerprint": "…", "kind": "crash",
"exceptionClass": "…", "topFrame": "a.b.c", "reports": 3, "devices": 2, "firstReceivedAt": "…",
"lastReceivedAt": "…"}]`, the most recent first.

### GET /v1/admin/crash-reports

The newest reports, filtered by any of `fingerprint`, `versionCode`, `householdId`, `deviceId` (requests for
access); `limit` default 100, at most 500. **200** `[{"id", "receivedAt", "occurredAt", "kind", "appVersion",
"versionCode", "buildType", "androidSdk", "deviceManufacturer", "deviceModel", "deviceId", "householdId",
"exceptionClass", "topFrame", "fingerprint"}]` (`deviceId` / `householdId` `null` for anonymous reports).

### GET /v1/admin/crash-reports/{id}

**200** `{"summary": {…as in the list}, "appLanguage", "foreground", "thread", "stackTrace", "anrTrace",
"nativeTombstone", "exitDescription", "context"}` · **404**. `context.captures[].sourceUrl` comes from an endpoint
without login: show it as text.

### DELETE /v1/admin/crash-reports

Deletes the reports of a household (`?householdId=`) or a device (`?deviceId=`), exactly one of them (requests for
deletion). **200** `{"deleted": 2}` · **400**.

### GET /v1/admin/feedback

Feedback from the app, newest first. Query `status` (`new | read | done`, default all), `householdId`, `limit`
(default 200, at most 500). **200** `[{"id", "createdAt", "householdId", "householdName", "personId", "personName",
"deviceId", "deviceName", "source", "text", "audioSeconds", "appVersion", "versionCode", "buildType", "language",
"origin", "status", "adminNote"}]` (`deviceName` null for a disconnected device, optional fields null when the app
did not send them) · **400** an unknown `status`. `text` comes from users: show it as text.

### GET /v1/admin/feedback/counts

**200** `{"newCount": 3, "total": 12}`.

### PATCH /v1/admin/feedback/{id}

Changes `status` (`new | read | done`) and / or `adminNote` (at most 4000 characters, `""` clears it).
**200** the feedback as in the list · **400** neither field, an unknown status · **404**.

### DELETE /v1/admin/feedback/{id}

**200** `{"deleted": 1}` · **404**.

### DELETE /v1/admin/feedback

All feedback of a household (`?householdId=`, required; requests for deletion). **200** `{"deleted": 2}` · **400**.

### Admin dashboard

`https://<server>/admin/`: a web page for the admin (Polish), behind the same Basic login (the browser asks for it).
It reads and changes data only through the admin endpoints of this section. Opening it without credentials does not
count as a failed admin login. A changing admin request (not GET) whose `Origin` header names another site answers
**403** `cross_origin` (the browser keeps the Basic login and would send it with requests other sites trigger).

The dashboard's views across all households (at most 500 rows each, newest first):

### GET /v1/admin/overview

**200** `{"serverTime": "…", "households": 2, "persons": 5, "devices": 7, "recipes": 40, "deletedRecipes": 3,
"captures": 80, "capturesByStatus": {"done": 70, "needs_decision": 2}, "blobs": 300, "blobBytes": 123456789,
"llmCostThisMonthUsd": 0.12, "llmCostTotalUsd": 1.85, "lastApiKeyCheck": {"checkedAt": "…", "success": true,
"errorType": null}}`; counts of live rows; costs of all Claude calls (comparisons and key checks included).
`lastApiKeyCheck` is `null` before the first check.

### GET /v1/admin/llm-costs

Query `months` (1–120, default 6: this month and the 5 before, UTC). **200** `[{"month": "2026-11", "householdId":
"…", "householdName": "Dom", "kind": "extraction | tagging | translation | api-key-check | dish-naming |
dish-image-describe | dish-image-generate", "model": "claude-haiku-5-5", "calls": 12, "costUsd": 0.0214}]`, newest
month first, then by cost; key checks and default dish images (system cost, never a household's) have no household. **400** for
`months` out of range.

### GET /v1/admin/dish-images

Default dish images (sketches shared by all households, one per dish key). Query `status` (`pending | ready | failed
| blocked`, all when omitted), `limit` (1–500, default 200). **200**

```json
{
  "state": {"enabled": true, "active": true, "pausedAt": null, "pauseReason": null,
            "spend": {"today": 0.031, "month": 0.412}, "maxUsdPerDay": 2.00, "maxUsdPerMonth": 20.00,
            "statuses": {"ready": 30, "pending": 1}},
  "reportedKeys": 1,
  "images": [{"dishKey": "pierogi ruskie", "status": "ready", "source": "catalog | generated",
              "description": "…", "blobSha256": "<sha256> | null", "recipes": 3, "attempts": 0, "error": null,
              "createdAt": "…", "readyAt": "…", "costUsd": 0.015,
              "reports": [{"id": "<uuid>", "comment": "… | null", "householdName": "…",
                           "recipeTitle": "… | null", "createdAt": "…", "currentImage": true}]}]
}
```

`active`: switched on and a FLUX key is set; `pausedAt`: generation stopped after the provider refused the account
(no credits, bad key) until `POST /v1/admin/dish-images/resume`; `spend`: naming, descriptions and images (Polish day
and month) against the global fuse; `recipes`: live recipes with that key. `status` also takes `reported` (keys with
open reports). Order: keys with open reports first (newest report first), then newest images. `reports`: the key's
open reports from the app (`POST /v1/recipes/{recipeId}/dish-image/report`), newest first; `currentImage` false =
reported before the key got a new image; `reportedKeys`: keys with open reports.

### POST /v1/admin/dish-images/{dishKey}/regenerate

Body optional `{"newDescription": false}` (`true`: also write the description again). A new sketch with another seed
in the background; recipes keep the old one until it is ready. Also unblocks a blocked key. **202**; **404** unknown
key.

### POST /v1/admin/dish-images/{dishKey}/block

The key's image disappears from every recipe at once and is never generated again (until regenerated); the key's open
reports are resolved. **204**; **404** unknown key.

### POST /v1/admin/dish-images/{dishKey}/resolve-reports

Marks the key's open reports resolved ("Rozpatrzono"); the image stays. Resolved reports are deleted after 90 days.
**204**; **404** no open reports of the key.

### POST /v1/admin/dish-images/resume

Ends a pause after an account error. **204**.

### GET /v1/admin/persons

Query `householdId` (optional), `deleted` (default `false`: only live persons). **200** `[{"personId": "…", "name":
"Ania", "householdId": "…", "householdName": "Dom", "owner": false, "formerOwner": false, "devices": 2, "createdAt":
"…", "lastUsedAt": "…", "deletedAt": null}]`; `devices` counts working devices; `formerOwner`: an owner before the
accounts rebuild (may claim a household without an owner).

### PATCH /v1/admin/persons/{personId}

Renames a live person. Body `{"name": "Ania"}` (1–50 characters). **200** the person, as in `GET /v1/admin/persons` ·
**400** · **404**.

### GET /v1/admin/recipes

Query `householdId`, `q` (part of the title; case and accents ignored), `deleted` (default `false`). **200**
`[{"recipeId": "…", "householdId": "…", "householdName": "Dom", "title": "…", "sourceSummary": "…", "thumbnailBlob":
"…", "needsReview": false, "deleted": false, "revisions": 2, "createdAt": "…", "updatedAt": "…"}]`, last changed first.

### GET /v1/admin/recipes/{recipeId}

**200** `{"recipe": {…as in the list}, "content": Recipe, "tags": ["meal:dinner"], "urls": ["https://…"],
"revisions": [{"revisionId": "…", "head": true, "origin": "MACHINE | USER", "needsReview": false, "captureId": "…",
"personName": "Ania", "createdAt": "…"}]}`, also for a deleted recipe (`content` of its last head) · **404**.

### GET /v1/admin/captures

Query `householdId`, `status` (comma-separated capture states). **200** `[{"captureId": "…", "householdId": "…",
"householdName": "Dom", "personName": "Ania", "deviceName": "Pixel 9", "sourceType": "WEB", "sourceUrl": "…", "title":
"…", "status": "done", "reason": null, "message": "…", "attachments": 1, "llmCostUsd": 0.0021, "receivedAt": "…",
"recipeIds": ["…"]}]`; `llmCostUsd`: the capture's extraction runs. `personName` and `deviceName` are `null` for a
person who left.

### GET /v1/admin/blobs/{sha256}

Any blob, as `GET /v1/blobs/{sha256}` without the household check (thumbnails and attachments in the dashboard).
**200** · **404**.

### POST /v1/admin/backups

Creates a full backup now: a ZIP with `database.dump` (`pg_dump --format=custom`), `blobs/` and `manifest.json`, in
the server's backup directory. Body (optional) `{"label": "core"}`: `[a-z0-9]` words joined by single hyphens, at
most 40 characters; it becomes part of the name. Takes as long as the dump and the copy of all blobs.

- **201** BackupInfo.
- **400** `invalid_request`: bad label.
- **409** `backup_running`: another backup is in progress.
- **409** `backup_exists`: same name within the same second.
- **500** `backup_failed`.

Restoring is not part of the API: `deploy/restore.sh` on the server (README, Restore).

### GET /v1/admin/backups

**200** `[BackupInfo]`, newest first.

### GET /v1/admin/backups/{name}

Downloads the ZIP: **200** `application/zip` with `Content-Disposition: attachment; filename="<name>"` · **404**.

### DELETE /v1/admin/backups/{name}

**204** · **404**.

### POST /v1/admin/llm-comparisons

Model comparison: runs the given LLM steps for each capture as comparison runs. They are stored for the report only:
never applied, they never change the capture's state, and later decisions and reprocessing ignore them.

```json
{"captureIds": ["…"], "steps": ["haiku", "sonnet"]}
```

While a next prompt version is being tried, `steps` may also name it, e.g. `haiku:p11` (none at the moment; p7 was
compared as `haiku:p7` before it became the current prompt on 2026-12-01). Without a recipe a run's
`validationErrors` also hold `no_recipe:<reason>` and `no_recipe_link:<url>`.

- **202** `{"queued": [{"captureId": "…", "step": "haiku", "jobId": "…"}]}`; the runs follow within seconds.
- **400** `invalid_request`: empty lists, more than 200 captures, or an unknown step.
- **404** `not_found`: a capture does not exist (nothing is queued).
- **503** `llm_unavailable`.

### GET /v1/admin/llm-comparisons

Query `captureIds` (comma-separated). Every run of each capture side by side:

```json
[{"captureId": "…", "sourceType": "IMAGE", "status": "needs_attention", "reason": "AWAITING_EXTRACTION",
  "runs": [{"run": { … }, "cacheHit": true, "candidates": [{ "title": "…", … }]}]}]
```

`run` has the fields of a run in `GET /v1/recipes/{recipeId}/extraction-stats` (`applied`: the run became a revision
of any recipe); `candidates` are the extracted recipes. **200** · **404** `not_found`.

### POST /v1/admin/llm-extractions

Reprocessing: the cascade from the first LLM step, as `POST /v1/captures/{captureId}/llm-extraction`, for several
captures. Body: either `{"captureIds": ["…"]}` or `{"reason": "AWAITING_EXTRACTION"}` (every capture whose state has
that reason).

- **202** `{"queued": ["…"], "skipped": [{"captureId": "…", "error": "not_found | extraction_in_progress | no_llm_input", "message": "…"}]}`.
- **400** `invalid_request`: both or neither of `captureIds` and `reason`, or more than 200 captures.
- **503** `llm_unavailable`.

### POST /v1/admin/api-key-check

Runs the API key check now: a minimal Claude request (`max_tokens: 0`) that succeeds only if the key authenticates
and the account can serve requests. On success the dead man's switch URL (`DEADMAN_API_KEY_URL`) is pinged, as by
the daily scheduled check. Every check is recorded.

**200** `{"id": "…", "checkedAt": "…", "success": true, "model": "claude-haiku-5-5", "errorType": null,
"httpStatus": null, "inputTokens": 8, "outputTokens": 0, "costUsd": 0.000001, "latencyMs": 450, "pinged": true}`;
on failure `success: false` with `errorType` (e.g. `authentication_error`, `credit_exhausted`,
`spend_limit_reached`, `billing_error`, `no_api_key`) and
`httpStatus`.
