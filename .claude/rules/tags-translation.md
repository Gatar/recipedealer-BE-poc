---
paths:
  - "src/main/java/com/gatar/recipedealer/tag/**"
  - "src/main/java/com/gatar/recipedealer/translation/**"
  - "src/main/java/com/gatar/recipedealer/llm/TagPrompt.java"
  - "src/main/java/com/gatar/recipedealer/llm/TranslatePrompt.java"
  - "src/main/java/com/gatar/recipedealer/recipe/ResolutionService.java"
  - "src/test/java/com/gatar/recipedealer/tag/**"
  - "src/test/java/com/gatar/recipedealer/translation/**"
---

# Tags, automatic tagging, translation

Dated history and effort comparisons: `docs/decisions.md` ("Tags and translation").

## Tags
- Two levels `category:tag`; each level has a `name` (stable readable id, `[a-z0-9-]`, e.g. `meal:breakfast`) and
  a `title` (shown, e.g. "Posiłek" / "Śniadanie"). Catalog order = the user's order (`position`).
- Assignments (`recipe_tag`) are not recipe content: no revision, no edit lock. Changing them, or renaming / moving /
  deleting a tag in use, bumps `recipe.updated_at` so the recipe comes again in the sync feed with its new `tags`.
- Tags are assigned manually (also with a NEW decision), and by Haiku for new recipes the user did not tag (below);
  no ingredient tags (ingredient search covers that).
- Starter catalog: `StarterTags` loads `resources/tags/starter.json` (checked at startup) and `HouseholdService.found`
  copies it into every household founded by a login; English ids, titles by the request's `language` (`pl`, or none:
  Polish; any other: English). Ordinary tags afterwards. Admin-made households get none; the production
  households founded before it got it by hand on 2026-12-26; the default household keeps its own Polish ids. Titles
  stay short: a filter pill shows two lines at most. The regression run deletes the starter catalog first and uses
  `regression/tags.json`.
- Recipe merge does not exist yet; when it comes, the target gets the union of both recipes' tags.

## Tagging of new recipes
- Every NEW decision without tags (auto-NEW, the user's NEW without `tags`, manual captures) requests a tagging
  (`AutoTagRepository.request` in `ResolutionService.applyDecision`, row in `auto_tagging`); a NEW with tags chosen by
  the user, UPDATEs, forced re-reads of applied captures and existing recipes are never tagged automatically.
- Only tags of the catalog (schema enum of the ids; `TagPrompt`); none is a valid answer. Prompt `t2`: fewer tags,
  usually one per category, cuisine of the dish not of the site, same-titled tags read with their category. Input:
  the head content as text (title, servings, times, ingredients, steps, notes), no photos. Model / effort:
  `recipedealer.tagging` (Haiku, `high`; `low` gives wrong tags).
- Before `done`: a pending tagging keeps the capture `processing` (`ResolutionService.updateState`); the tagging job
  (`process_capture` job with step `tagging`, so `hasActive` counts it; `JobWorker` dispatches to `AutoTagger`) calls
  the model outside a transaction, assigns the tags only if the recipe is live and still untagged, then
  `refreshState`. Any LLM failure only leaves the recipe untagged (no job retry).
- Not requested without an API key or with an empty catalog, so captures never wait for nothing. Off in the shared
  test context (`IntegrationTest` properties); `AutoTagTest` turns it on with `@TestPropertySource`.
- Usage per tagging on the row; `extraction-stats` lists it as a run with step `tagging`.

## Translation of new recipes
- The app sends header `Translate-To: <device language>` on the upload when its setting is on; stored in
  `capture.translate_to` on insert (the capture contract stays as it is). Every machine revision such a capture makes
  the head (NEW, also decided on another device; UPDATE; re-read via `applyAutomatic`: a re-read
  must not undo the translation) requests a translation (`AutoTranslationRepository.request`). Only when the
  content's `language` is known and differs: never content already in the target language or without a language
  (a model can only spoil it); `AutoTranslator` checks the head's language again before calling.
  Only a NEW recipe is tagged afterwards (`tag_after`).
- The translation is a MACHINE revision (head; the original stays in the history; `run_id` = the head's run, as the
  schema requires one for machine revisions), skipped when the head is a USER revision or changed meanwhile.
- `TranslatePrompt` (version `r2`): texts only (title, servings text, group names, items, notes); quantities as
  written, only fixed-factor units (°F, oz, lb, fl oz, pint, quart, gallon, inch) converted to metric with the
  original in parentheses; cups / spoons never (no guessing, only arithmetic). `r2`: a metric value
  the source already gives is kept alone (`r1` wrote "177°C (350°F; 175°C)" for "350°F (175°C)"); not tested on
  production. An answer with a different number of groups or items is rejected (`invalid_output`). Haiku, effort
  `high` (`recipedealer.translation`).
- Order: translation job (step `translation`), then the tagging request (tags from the translated text); a pending
  translation keeps the capture `processing` like a pending tagging. A failed translation still tags.
- Usage per translation in `auto_translation`, `extraction-stats` step `translation`.
