---
paths:
  - "src/main/java/com/gatar/recipedealer/dishimage/**"
  - "src/test/java/com/gatar/recipedealer/dishimage/**"
  - "src/main/java/com/gatar/recipedealer/admin/DishImageAdminController.java"
  - "src/main/resources/dish-catalog/**"
  - "src/main/resources/db/migration/V33__dish_images.sql"
---

# Default dish images

Plan and reasons: `../docs/dish-images.md` (meta-repo); prompt tests and the catalog build:
`../experiments/dish-images/` (local only, not committed).

- A recipe gets a sketch only when nothing else gives a thumbnail **and** its head has no `images[0]` at all
  (`RecipeRepository.DISH_SKETCH`, last term of the thumbnail coalesce in `moveHead` / `refreshWhere`): the app shows
  `images[0]` itself when the server has no copy, and a sketch must not hide it. Views say `thumbnailKind`
  (`photo | generated`, `RecipeRepository.THUMBNAIL_KIND`); the app draws the "✦ AI" chip.
- `DishImageService.drain` (`DishImagePoller`, every minute with the job worker, switch `DISH_IMAGES_ENABLED`, off by
  default; naming / generation also need `BFL_API_KEY`):
  1. sample recipes whose title is still the pack's → the catalog's fixed key (`DishCatalog.samples`, no Claude);
  2. naming (`DishPrompts` `n2`, Haiku effort low): title, ≤ 8 ingredients, first step → generic English `dishKey`;
     the system prompt lists the existing keys (ready / pending) so the same dish reuses its key. Candidates: live
     recipe of a live household, no `images[0]`, thumbnail none or a sketch, title ≠ `recipe_dish.title`, head older
     than `delay` (15 min), < 3 failed namings of that title, none in the last hour. Server normalizes the key
     (ASCII letters, 2–60 chars, ≤ 6 words) and never trusts it further;
  3. a key nobody has → `dish_image` pending (new-key limit per household and month); description (`d2`) from the
     key alone, then FLUX (`HttpBflClient`, EU endpoint, `x-key` only to https `*.bfl.ai`, the signed result URL
     fetched without it at once) → `Images.photo` WebP → every recipe with the key (`refreshThumbnailsOfDish`).
- System cost, never `LlmBudget`: `dish_naming` (one row per call, holds the title: purged with recipe / household)
  and `dish_image_cost` (describe / each FLUX attempt). Global fuse `max-usd-per-day` / `-month` (Polish calendar)
  over both; per household `namings-per-household-month`, `new-keys-per-household-month`. Admin costs list them as
  `dish-naming`, `dish-image-*` without a household.
- Errors: FLUX 401/402/403 → global pause (`dish_image_state`) + alarm `dish_images_paused`, until
  `POST /v1/admin/dish-images/resume`; transient / rejected → backoff 1, 4, 16, 64 × `retry-base`, 5 attempts;
  moderated → failed. Claude unavailable → nothing recorded, tried next round.
- Admin: regenerate (new seed, old image shown until the new one is ready, old blob to the janitor; also unblocks),
  block (blob gone from every recipe at once). Dashboard tab "Obrazki dań".
- Starter catalog `resources/dish-catalog/` (26 WebP + `catalog.json`, same model and prompt `s1`):
  `DishCatalogImporter` at startup makes missing / pending / failed keys ready (cost 0); ready and blocked keys are
  left alone. The app bundles the 4 sample sketches byte-identical (`assets/samples/images/`, `SampleRecipesTest`).
- Blob rules: `dish_image` is in `BlobJanitor.UNREFERENCED` and the media-type lookups; a household sees the sketch
  through `recipe.thumbnail_blob` (`BlobController.VISIBLE`), so a blocked or replaced sketch stops being served.
- Tests: `DishImageTest` (stubs `StubClaudeClient`, `StubBflClient`; marks other classes' recipes as named first,
  because the database is shared).
