---
paths:
  - "src/main/java/com/gatar/recipedealer/photo/**"
  - "src/main/java/com/gatar/recipedealer/blob/**"
  - "src/main/java/com/gatar/recipedealer/purge/**"
  - "src/main/java/com/gatar/recipedealer/webimage/**"
  - "src/main/java/com/gatar/recipedealer/pdfimage/**"
  - "src/main/java/com/gatar/recipedealer/backup/**"
  - "src/main/java/com/gatar/recipedealer/export/**"
  - "src/main/java/com/gatar/recipedealer/feedback/**"
  - "src/main/java/com/gatar/recipedealer/admin/FeedbackAdminController.java"
  - "src/main/java/com/gatar/recipedealer/common/Images.java"
  - "src/main/java/com/gatar/recipedealer/capture/CaptureDeletionService.java"
  - "src/main/java/com/gatar/recipedealer/auth/DeviceTokenService.java"
  - "src/main/java/com/gatar/recipedealer/household/HouseholdService.java"
  - "src/main/resources/db/migration/**"
  - "deploy/**"
  - "www/**"
  - "Dockerfile"
---

# Photos, blobs, deletion, backups, export

Data collected, processors, retention or deletion changed → update `www/privacy.html` in the same commit.
Dated history, measurements and rejected options: `docs/decisions.md` ("Data lifecycle").

## Backups
- On request through the admin API: ZIP with `pg_dump` + blobs + manifest in `/srv/recipedealer/backups`, kept until
  deleted. The app image carries `postgresql-client-18` from PGDG, pinned to the postgres image's version
  (`18.6-1.pgdg24.04+2`); bump both together. Tests dump inside the Testcontainers container instead.
- Restore only on the server (`deploy/restore.sh`), never through the API; it saves a pre-restore dump first.

## Household data export
- `export/HouseholdExportService` (plan: `../docs/data-export.md`; terms section 7, privacy section 7): one ZIP for
  the whole household, the same for owner, members and the admin: `export.json` (household, logins, persons, devices,
  live recipes with **all** revisions, captures with `share` + source, completed exports) and `photos/` (uploads the
  live heads show). No hashes or secrets. Built in one read-only REPEATABLE READ transaction, then streamed.
- `POST /v1/household/export` (any device): once per 30 days per household (`household_export`, V34: a completed
  `app` row; 429 `export_limit_reached` + `nextExportAt`), 409 `export_running` while another one is written (rows
  older than 1 h count as dead). A failed or cut-off write sets `failed_at` and does not count.
- `GET /v1/admin/households/{id}/export`: no limit, `source = admin`, for requests by e-mail (README procedure: only
  to the owner's login address). Rows go with the household purge.
- New personal data → add it to the export too (`export.json` lists everything the household has; feedback is in it,
  without the admin's status and note). Exception: crash reports (technical data; on request the admin looks them up
  with `GET /v1/admin/crash-reports?householdId=`).

## Feedback
- `feedback/FeedbackService` (V37 `feedback`, plan `../docs/feedback.md`): `POST /v1/feedback`, any device, **text
  only** (spoken feedback is transcribed on the phone through `POST /v1/transcriptions` and corrected by the user;
  nothing here touches audio). Household, person and device come from the token, never from the body. 1–4000 chars,
  20 / device / 24 h in memory (429 `feedback_limit_reached`).
- Admin switch `server_setting` `feedback_enabled`, **off by default** (positive, unlike the crash / social video
  switches): `PATCH /v1/admin/client-settings` `feedbackEnabled`, `GET /v1/client-config` `feedback`; off = 403
  `feedback_disabled`. Meant for test phases only.
- Deletion: `deletePerson` deletes the person's feedback, household deletion (`deleteCrashReportsAndFeedback`) the
  household's at once (a restored household comes back without it), the purge again; revoking a device keeps it
  (`device_id ON DELETE SET NULL`). 180-day retention hourly (`scheduledCleanup`).
- Admin: `FeedbackAdminController` (list per status / household, counts, status + note, delete one or a household's);
  dashboard tab "Opinie" with a new-count badge, text always inserted as text.

## Crash reports
- `diagnostics/CrashReportService` (V35 `crash_report`, plan `../docs/crash-reporting.md`): `POST
  /v1/diagnostics/crash-reports`, open without a login (`permitAll`; a valid token ties the report to the device and
  household, a missing or dead token makes it anonymous, never 401). Body read with a bound (1.5 MiB, 413
  `crash_report_too_large`) before Jackson; `nativeTombstone` up to 1 MiB of base64 (gzipped protobuf from app
  2.8.2, raw before; stored as sent, decoded off the server by `retrace-crash.sh --tombstone`); fields checked, unknown `context` keys dropped, unknown `kind` = `other`.
- Limits in memory (`SlidingWindows`, own instances, not `LoginRateLimiter`'s): 50 / device / 24 h, 20 anonymous /
  address / h (429), 500 anonymous / 24 h in total (then 202 and dropped). Admin switch `server_setting`
  `crash_reports_disabled` (`PATCH /v1/admin/client-settings` `crashReportsDisabled`; `GET /v1/client-config`
  `crashReports`): 202, nothing stored.
- `CrashFingerprint`: deepest top-level cause (indented `Caused by:` lines belong to `Suppressed:` blocks) + 5 frames without lines (crash), main thread frames (ANR), else kind + exit
  description without numbers; admin groups per `build_type` + `version_code` + fingerprint (R8, debug keeps the
  release's version code).
- Deletion: devices and persons are only marked revoked, so `DeviceTokenService.revoke` / `deletePerson` delete
  their reports explicitly; `HouseholdService.deleteHousehold` deletes the household's at once (source data), the
  purge again; 90-day retention hourly (`scheduledCleanup`). Admin: `CrashReportAdminController`.
- Dashboard tab "Awarie" (`static/admin`): groups (period, build type), the reports of a group, of a household or of
  a device (lookup and deletion on request: never a whole group), report detail with copy buttons for the trace
  (retraced off the server: `RecipeDealerAndroid/scripts/retrace-crash.sh`). `context.captures[].sourceUrl` is shown
  as plain text, never a link (it comes from an unauthenticated endpoint); "Pokaż przepis" only when the recipe
  belongs to the reporting device's household. The switch sits in "Przegląd".

## Capture deletion
`DELETE /v1/captures/{id}` (`CaptureDeletionService`) removes a capture that never became a recipe completely (rows,
runs, decisions, and the blobs nothing else uses; files after the commit). 409 `capture_applied` /
`extraction_in_progress`. The capture tables stay immutable: V15 allows `DELETE` only in a transaction with
`set_config('rd.delete_capture', 'on', true)`. A backup running at that moment can fail on the vanished file; run it
again.

## Permanent deletion
- Deleted means gone for good: nothing can be restored after the purge.
- Accounts: wiped at once (`DeviceTokenService.deleteUser`, see `.claude/rules/accounts-households.md`).
- Recipes and households: `DELETE` marks them (`deleted_at`; a recipe's keys are freed at once), `PurgeService`
  purges them in the background (`PurgePoller`, every 5 min with the job worker) once no job of their captures is
  `running` (queued ones are dropped; the jobs are locked meanwhile, so the worker cannot claim them).
  - A recipe loses revisions, keys, tags, locks, taggings, translations and the captures only it used (runs,
    decisions, attachments, photos, files). The row stays as the sync tombstone with `purged_at` (head and content
    columns NULL; the sync feed LEFT JOINs the head). A capture another recipe still uses stays.
  - A household loses everything incl. users, devices and the household row (no tombstones: no device is left),
    only once `purge_after` passed (V32, restore period, default 30 days; NULL for households deleted before V32:
    `coalesce(purge_after, deleted_at)`). Meanwhile `HouseholdSources.stripDeleted` (with the purge poller) removes
    its sources at once: captures that never became a recipe (with queued jobs) go completely, applied captures lose
    their originals (`OriginalsCleanup.removeNow`, the thumbnail kept as WebP); `sources_removed_at` marks it done
    (not while a job runs). The capture body (contract JSON incl. page text) of applied captures waits for the purge
    with its recipe (immutable rows).
- Revisions can be deleted like captures (V24: `recipe_revision_delete_guard`, same `rd.delete_capture` switch;
  `CaptureDeletionService.allowDeletes`). `BlobJanitor` deletes blob rows nothing refers to, files after the commit.

## Photo storage
- Every photo the server stores (uploads, web copies, PDF photos, dish cut-outs) is WebP of at most 1280 px
  (`Images.photo`, quality 80, no metadata), encoded by `cwebp` (Ubuntu package `webp`, pinned in the Dockerfile,
  installed in CI; Java has no WebP encoder) from PPM on stdin. Reading WebP: TwelveMonkeys `imageio-webp`. A web
  photo the server cannot decode (e.g. AVIF) is stored as it came. Media types: `media_type` on `user_photo`,
  `dish_photo`, `pdf_image`, `web_image`.
- Older JPEGs: `PhotoService.convertToWebp` (with the purge poller) converts dish, PDF and web photos and moves the
  recipes' thumbnails (bumping `updated_at`); uploads stay JPEG (immutable revisions name them by hash).
- Only current photos (`PhotoService.sweep` via `PhotoCleanupPoller`, nightly 04:30 and after a purge): an upload no
  live head shows and no thumbnail / not-done capture needs goes at once if a revision or capture named it
  (replaced; older revisions do not keep their photos), after 7 days if nothing ever did
  (`recipedealer.photos.unused-grace`); web copies no live head shows; dish and PDF photos of done captures that are
  no thumbnail (row kept, blob NULL, so nothing is searched or cut out again). Restoring a revision drops its deleted
  `blob:` photo (`withoutDeletedPhotos`) instead of 400.
- Phone attachments: see "Originals" below. The app already sends photos as upright JPEG ≤ 1600 px.

## Recipe photos from the phone
- `POST /v1/blobs` (part `image`, `PhotoService`): whatever is sent is re-encoded as WebP ≤ 1280 px on the longer
  edge (camera photos of several MB must not fill the storage); huge images are decoded subsampled. Row in
  `user_photo`. EXIF orientation is not applied (the app sends the photo upright).
- The recipe references it in its content: `images[0] = "blob:<sha256>"`, saved as a normal USER revision (history,
  edit lock). Not a `data:` URI (it bloats every sync). A revision naming an unknown `blob:` is 400 `unknown_photo`.
  Thumbnail order: user photo, then `web_image`, then capture photo, then (only without any `images[0]`) the shared
  dish sketch (`RecipeRepository`, `dish-images.md`).
- A capture may carry the ref in `recipe.images[0]` too (the app's manual entry / corrected preview); the new recipe
  keeps it like any page photo. Not validated at upload: an unknown ref simply gives no thumbnail.

## Web photos
`WebImageService` downloads live heads' `images[0]` into the blob store (`web_image`, one row per URL; poll every
minute with the job worker; 404 / not an image / too large / private address = given up, other failures retried 1 h,
4 h, 16 h, … up to 5 attempts). `thumbnail_blob` = that copy, else the newest capture photo of the recipe. Never
fetch from private addresses (`allow-private-addresses` is for tests only).

## PDF photos
`PdfImageService` (PDFBox, poll every minute with the job worker) searches every PDF attachment once: the largest image
(shorter edge ≥ 200 px, stencil masks ignored, images in forms included) of the first page that has one, pages in
order; no image → no photo, pages are never rendered. Stored as WebP ≤ 1280 px in `pdf_image` (one row per
attachment, also for "none" / damaged) and used like a photo attachment for the thumbnail.

## Originals and upload limits
- `OriginalsCleanup` (nightly with `PhotoCleanupPoller`): attachments of captures that are `done`, with no active job,
  whose last decision (`capture_resolution.applied_at`) and state change are older than `recipedealer.originals.keep-for`
  (7 days); the default household is left out (regression corpus, model comparisons). The app never shows originals;
  7 days cover "try again" and an admin reprocessing, and match the photo grace and the backups.
- A photo / screenshot that is a live recipe's thumbnail is kept first as a WebP (`Images.photo`) in `dish_photo` of
  the capture's newest succeeded run without one (its heuristic run), so `RecipeRepository.CAPTURE_PHOTO` uses it;
  no such run → the capture keeps its originals (warning). PDF photos (`pdf_image`, FK to `capture_attachment` dropped
  in V27) and dish cut-outs stay anyway.
- Attachment rows are deleted with the `rd.delete_capture` switch and recorded in `attachment_removal`; files go
  through `BlobJanitor` once nothing else uses them (the same file can be in several households).
- Mode `recipedealer.originals.mode` / `ORIGINALS_CLEANUP`: `delete` (default), `dry-run` (logs every file it would
  remove), `off`.
- Upload limits (`CaptureIngestService`, `recipedealer.captures.*`, for every household): capture part ≤ 1 MiB (413
  `capture_too_large`), ≤ 10 pages (PDF pages counted with PDFBox + one per photo / screenshot; 400
  `too_many_pages`), plan limit `captures_per_day` within 24 h under the household lock (429 `too_many_captures`,
  the app retries). Only new captures; a stored one sent again is 200.
