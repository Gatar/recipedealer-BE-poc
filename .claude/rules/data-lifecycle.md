---
paths:
  - "src/main/java/com/gatar/recipedealer/photo/**"
  - "src/main/java/com/gatar/recipedealer/blob/**"
  - "src/main/java/com/gatar/recipedealer/purge/**"
  - "src/main/java/com/gatar/recipedealer/webimage/**"
  - "src/main/java/com/gatar/recipedealer/pdfimage/**"
  - "src/main/java/com/gatar/recipedealer/backup/**"
  - "src/main/java/com/gatar/recipedealer/common/Images.java"
  - "src/main/java/com/gatar/recipedealer/capture/CaptureDeletionService.java"
  - "src/main/java/com/gatar/recipedealer/auth/DeviceTokenService.java"
  - "src/main/java/com/gatar/recipedealer/household/HouseholdService.java"
  - "src/main/resources/db/migration/**"
  - "deploy/**"
  - "www/**"
  - "Dockerfile"
---

# Photos, blobs, deletion, backups

Data collected, processors, retention or deletion changed → update `www/privacy.html` in the same commit.

## Backups (agreed 2026-10-26)
- On request through the admin API: ZIP with `pg_dump` + blobs + manifest in `/srv/recipedealer/backups`, kept until
  deleted. The app image carries `postgresql-client-18` from PGDG, pinned to the postgres image's version
  (`18.6-1.pgdg24.04+2`); bump both together. Tests dump inside the Testcontainers container instead.
- Restore only on the server (`deploy/restore.sh`), never through the API; it saves a pre-restore dump first.
- Later option, not decided: off-site copies (restic to a Hetzner Storage Box / Object Storage).

## Capture deletion (user, 2026-10-28; e.g. an invoice shared by mistake)
`DELETE /v1/captures/{id}` (`CaptureDeletionService`) removes a capture that never became a recipe completely (rows,
runs, decisions, and the blobs nothing else uses; files after the commit). 409 `capture_applied` /
`extraction_in_progress`. The capture tables stay immutable: V15 allows `DELETE` only in a transaction with
`set_config('rd.delete_capture', 'on', true)`. A backup running at that moment can fail on the vanished file; run it
again.

## Permanent deletion (agreed 2026-11-27)
- User: deleted means gone for good; nothing can be restored (a manual dump before the switch is in
  `/srv/recipedealer/manual-backups/pre-hard-delete-2026-11-27/`).
- Accounts: wiped at once (`DeviceTokenService.deleteUser`, see `.claude/rules/accounts-households.md`).
- Recipes and households: `DELETE` marks them (`deleted_at`; a recipe's keys are freed at once), `PurgeService`
  purges them in the background (`PurgePoller`, every 5 min with the job worker) once no job of their captures is
  `running` (queued ones are dropped; the jobs are locked meanwhile, so the worker cannot claim them).
  - A recipe loses revisions, keys, tags, locks, taggings, translations and the captures only it used (runs,
    decisions, attachments, photos, files). The row stays as the sync tombstone with `purged_at` (head and content
    columns NULL; the sync feed LEFT JOINs the head). A capture another recipe still uses stays.
  - A household loses everything incl. users, devices and the household row (no tombstones: no device is left).
- Revisions can be deleted like captures (V24: `recipe_revision_delete_guard`, same `rd.delete_capture` switch;
  `CaptureDeletionService.allowDeletes`). `BlobJanitor` deletes blob rows nothing refers to, files after the commit.

## Photo storage (agreed 2026-11-27)
- Every photo the server stores (uploads, web copies, PDF photos, dish cut-outs) is WebP of at most 1280 px
  (`Images.photo`, quality 80, no metadata), encoded by `cwebp` (Ubuntu package `webp`, pinned in the Dockerfile,
  installed in CI; Java has no WebP encoder) from PPM on stdin. Reading WebP: TwelveMonkeys `imageio-webp`. A web
  photo the server cannot decode (e.g. AVIF) is stored as it came. Media types: `media_type` on `user_photo`,
  `dish_photo`, `pdf_image`, `web_image`.
- Older JPEGs: `PhotoService.convertToWebp` (with the purge poller) converts dish, PDF and web photos and moves the
  recipes' thumbnails (bumping `updated_at`); uploads stay JPEG (immutable revisions name them by hash).
- Only current photos (`PhotoService.sweep`, nightly 04:30 and after a purge): an upload no live head shows and no
  thumbnail / not-done capture needs goes at once if a revision or capture named it (replaced), after 7 days if
  nothing ever did; web copies no live head shows; dish and PDF photos of done captures that are no thumbnail (row
  kept, blob NULL, so nothing is searched or cut out again). Restoring a revision drops its deleted `blob:` photo
  (`withoutDeletedPhotos`) instead of 400.
- Phone attachments are kept while their recipe exists (user: needed for re-reading; PDFs are most of the space, "if
  they become a problem we'll think"). The app already sends photos as upright JPEG ≤ 1600 px.

## Recipe photos from the phone (agreed 2026-10-24 option a, built 2026-11-03)
- `POST /v1/blobs` (part `image`, `PhotoService`): whatever is sent is re-encoded as WebP ≤ 1280 px on the longer
  edge (user, 2026-11-03: camera photos of several MB must not fill the storage; WebP since 2026-11-27); huge images
  are decoded subsampled. Row in `user_photo`. EXIF orientation is not applied (the app sends the photo upright).
- The recipe references it in its content: `images[0] = "blob:<sha256>"`, saved as a normal USER revision (history,
  edit lock). Not a `data:` URI (rejected: bloats every sync). A revision naming an unknown `blob:` is 400
  `unknown_photo`. Thumbnail order: user photo, then `web_image`, then capture photo (`RecipeRepository`).
- A capture may carry the ref in `recipe.images[0]` too (the app's manual entry / corrected preview); the new recipe
  keeps it like any page photo. Not validated at upload: an unknown ref simply gives no thumbnail.
- Photos that are not current are deleted by `PhotoCleanupPoller` (daily 04:30; grace for never-used uploads
  `recipedealer.photos.unused-grace`, 7 days); since 2026-11-27 older revisions no longer keep theirs (see "Photo
  storage").

## Web photos (agreed 2026-10-27)
`WebImageService` downloads live heads' `images[0]` into the blob store (`web_image`, one row per URL; poll every
minute with the job worker; 404 / not an image / too large / private address = given up, other failures retried 1 h,
4 h, 16 h, … up to 5 attempts). `thumbnail_blob` = that copy, else the newest capture photo of the recipe. Never
fetch from private addresses (`allow-private-addresses` is for tests only).

## PDF photos (2026-10-28)
`PdfImageService` (PDFBox, poll every minute with the job worker) searches every PDF attachment once: the largest image
(shorter edge ≥ 200 px, stencil masks ignored, images in forms included) of the first page that has one, pages in
order; no image → no photo, pages are never rendered. Stored as WebP ≤ 1280 px (JPEG ≤ 1600 px before 2026-11-27) in
`pdf_image` (one row per attachment, also for "none" / damaged) and used like a photo attachment for the thumbnail.
