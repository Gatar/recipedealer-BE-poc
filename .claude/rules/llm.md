---
paths:
  - "src/main/java/com/gatar/recipedealer/llm/**"
  - "src/main/java/com/gatar/recipedealer/transcription/**"
  - "src/test/java/com/gatar/recipedealer/transcription/**"
  - "src/main/java/com/gatar/recipedealer/processing/**"
  - "src/main/java/com/gatar/recipedealer/recipe/CandidateService.java"
  - "src/main/java/com/gatar/recipedealer/recipe/RevisionService.java"
  - "src/main/java/com/gatar/recipedealer/recipe/ResolutionService.java"
  - "src/main/java/com/gatar/recipedealer/admin/LlmAdminController.java"
  - "src/test/java/com/gatar/recipedealer/llm/**"
  - "src/test/java/com/gatar/recipedealer/processing/**"
  - "docs/add-llm-prompt.txt"
---

# Processing and LLM extraction

Dated history, comparisons and rejected options: `docs/decisions.md` ("LLM").

## LLM extraction (task prompt `docs/add-llm-prompt.txt`)
- Cascade heuristic (`PassthroughExtractor`) → Claude Haiku → Claude Sonnet (`ExtractionCascade`, steps
  `heuristic | haiku | sonnet`); the next step runs only when the previous one fails validation
  (`ExtractionValidator`: title, ≥1 ingredient, ≥1 step, schema-conforming output, `stop_reason` not `max_tokens` /
  `refusal`, `recipeFound` not false). The heuristic needs ≥2 ingredients and ≥2 steps (one of each is a misread;
  `too_few_ingredients` / `too_few_steps`): a partial result goes to Haiku. A `MANUAL` capture never goes to an AI
  (`Capture.manual`): saved as typed with ≥1 ingredient and ≥1 step, no AI ledger usage.
- Handwriting goes to Sonnet: the model returns `handwritten` (prompt rule 16); a step with `handwriting: false`
  (Haiku, `application.yaml`) then fails validation with `handwritten` although its answer is complete, because it
  misreads words and amounts plausibly. Sonnet fails → Haiku's reading is applied. Prompt rules, larger images or
  leaving out the OCR text do not help Haiku (measured, `docs/decisions.md` 2026-12-26).
- One job = one step = one `processing_run` (purpose `pipeline | forced | comparison`, `cascade_id` groups a pass);
  the next step is enqueued in the transaction that finishes the previous one. A run failing validation is
  `rejected` (candidates kept, `needs_review` true). All steps fail → the best non-empty run of the cascade is
  applied (promoted to `succeeded`, later steps win ties); all empty → `AWAITING_EXTRACTION`. A forced cascade
  without a valid result never replaces what a capture already applied.
- Transient API errors (5xx, 529, 429, timeouts) retry the same step (SDK `max-retries` 2, then job backoff); auth /
  permission / credit (401/402/403, and the credit / spend limit errors below) end the job at once
  (`NonRetryableProcessingException`, capture `needs_attention` / `LLM_UNAVAILABLE`, never resumed by the server); other
  4xx → `LLM_REQUEST_REJECTED`. SDK timeout 150 s × 3 < lease 10 min.
- Recipes without an ingredient list (ingredients only named in the steps): Haiku returns no ingredients and the
  cascade escalates to Sonnet, which lists them. Do not add a prompt rule to derive ingredients from the steps (it
  pushes the model to make ingredients up); Sonnet handles these.
- Refusals: no server-side refusal fallback (`fallbacks` param); a refusal is a validation failure
  (`refusal:<category>`) and escalates.
- SDK `com.anthropic:anthropic-java` (3.3.0) behind `ClaudeClient` (`AnthropicClaudeClient`; tests use a stub, the
  real API only in the opt-in `ClaudeApiTest` with `CLAUDE_IT=true`). It uses Jackson 2 (Boot-managed 2.21.x) next
  to Jackson 3. SDK 3.x sends the key as `Authorization: Bearer`.
- Input text also carries the phone's own recipe fields (`LlmInputBuilder.phoneRecipe`): Readability leaves the
  recipe card out on some sites (allrecipes: no steps in `readableText`).
- Request: static English system prompt (`RecipePrompt.SYSTEM_PROMPT`, version `p10` in the extractor version) with
  `cache_control` ephemeral on it, no top-level caching; structured output schema (internal, from `$defs/recipe`,
  no `images`, plus `recipeFound` and `dishPhoto`); effort `medium` for both models, thinking left at the model
  default; max_tokens 16000. Input: attachments (images, PDFs base64) then the phone's text (`raw.text`, `pdfText`,
  `ocr.text`, `web.readableText`). Images > 2000 px are downscaled, tall screenshots cut into 2000 px tiles; a PDF
  that does not fit into one request (~23 MiB) is left out (no Files API).
- LLM output has provenance stage `llm`, a weak stage in `ReviewPolicy`: every LLM result `needsReview`.
- Prompt `p10` (`RecipePrompt.CURRENT`; p8 and p9 were experiment drafts, never deployed): the input names the source kind (`LlmInputBuilder.sourceKind`: social video,
  AI chat, web page, …) with rules per kind: a social video must really hold a recipe (an advert listing products
  is `incomplete`); an AI chat gives the last complete version plus later additions and changes, never mixed drafts:
  a later "I don't have X" removes X from ingredients and steps, of several offered replacements the first /
  recommended goes into the recipe and the others into notes, changed steps replace the old ones (regression case
  `ai-gemini-curry`). Without a recipe the model returns `noRecipe.reason` (`only_title | elsewhere | incomplete |
  not_food`) and `link`; `ClaudeExtractor` records them in the run's `validation_errors` (`no_recipe:<reason>`,
  `no_recipe_link:<url>`, a link equal to the source address dropped) and `CaptureView` shows the newest one
  (`noRecipeReason`, `noRecipeLink`) for `AWAITING_EXTRACTION`.
- An AI chat's page images (logos, preview cards: `ogimg.chatgpt.com`, `claude_ogimage.png`, Gemini's) are dropped
  from every candidate (`RecipeContent.withoutWebImages`, `blob:` refs kept), so the recipe gets a dish sketch.
- A next prompt is tried as `RecipePrompt.DRAFT` in comparison steps (e.g. `haiku:p11`) before it replaces the current
  one; the regression cases run the draft automatically while `RecipePrompt.DRAFT` exists.
- `POST /v1/captures/{captureId}/llm-extraction`: a device tries a failed reading again (only `needs_attention` with
  `LlmExtractionService.RETRYABLE` reasons, the app's "Try again"; at most 2 per capture, `capture_retry`; 409
  `not_retryable` / `retry_limit_reached`), cascade from Haiku, through the AI ledger like any capture
  (`accounts-households.md`, "Plans, limits and the AI ledger"). Re-reading anything else is the admin's
  reprocessing (no limit); tests of forced re-reads use it.
- Usage per run on `processing_run` (model, stop_reason, tokens incl. cache, latency, `cost_usd` with the configured
  prices at finish time; Haiku 5.5 has long-context prices above 100k prompt tokens). Per recipe:
  `GET /v1/recipes/{recipeId}/extraction-stats`, aggregated from the run rows on every request.
- Admin: comparison runs (`/v1/admin/llm-comparisons`) are never applied and never change `capture_state`;
  `latestCompletedRun` ignores them. Reprocessing: `/v1/admin/llm-extractions` (capture ids or a state reason).
- Used-up credit has no error type of its own: 400 `invalid_request_error`, only the message differs ("Your credit
  balance is too low…"); a spend limit set in the Console is a 400 too, the tier's cap a 429 with `error_code`
  `enforced_spend_limit_reached`. `AnthropicClaudeClient.spent` turns them into `credit_exhausted` /
  `spend_limit_reached` (kind `UNAVAILABLE`); `LlmException.outOfCredit()` adds 402 `billing_error`.
- Credit alarm (`CreditAlarm`): the `ClaudeClient` bean is wrapped in `CreditMonitoringClaudeClient`, so every call
  (extraction, tags, translation, dish names, key check) reports. Incident = the open `admin_alarm` row
  `anthropic_credit` (at most one, unique index; `mailed_at` = last mail): mail to `recipedealer.alarms.mail-to`
  (`ADMIN_ALARM_MAIL_TO`) at the start, every 24 h and at the end; no address → dashboard and log only. A successful
  call that started after the incident ends it; `CreditPoller` pings every 15 min while it is open. An invalid key
  (401) raises nothing here. `LlmTestConfiguration` replaces the wrapped client; `CreditAlarmTest` wraps the stub.
- API key dead man's switch: daily `max_tokens: 0` request to Haiku (`ApiKeyCheck`, own schedule, not the job
  queue), recorded in `api_key_check`, pings `DEADMAN_API_KEY_URL` only on success; `POST /v1/admin/api-key-check`
  runs it now. The provider's `/fail` endpoint is not used.

## Auto-NEW
Processing stores NEW (capture's user/device, no tags) for a candidate without a decision that matches no live recipe
(`CandidateService.hasMatch`: identity key, URL or similar title); otherwise `needs_decision`. Switch:
`recipedealer.processing.auto-new` (off in tests, `AutoNewTest` runs its own service).

## Dish photos from photos / screenshots
The LLM step also returns `dishPhoto` (image number from the labels "Image N, name:", box in thousandths of that
image, not pixels: the API may downscale internally); `DishPhotoCropper` cuts it out of the original attachment
(tiles mapped back), WebP ≤ 1280 px, shorter edge ≥ 200 px, into `dish_photo` (one row per LLM run that saw images; no
blob = no dish). The first box is rough, so the same model takes a second look (`RecipePrompt.DISH_PHOTO_PROMPT`, the
box + 50 % margin on each side) and gives the exact edges; its usage is added to the run; if it fails, the first box
stays (not turned); a refined box far from the first one is ignored. Rotation: the second look also gets the whole
page turned 0/90/180/270° (A–D, 768 px) and picks the version whose text reads normally (asking for degrees or letter
direction instead fails on sideways pages). The newest succeeded (non-comparison) LLM run of a capture that found a
dish gives the cut-out; a later run that finds none keeps it; no run found one → no thumbnail (a photo of only text),
refreshed after every such run even without a new revision; captures no LLM run judged (heuristic) keep the raw
attachment.

## Photos in the content (a new reading must not lose the photo)
LLM answers have no `images`, so a single candidate keeps the capture's own `recipe.images` (the page photo;
`ProcessingService.candidates`), and a machine revision without `images` keeps the head's
(`RevisionService.addRevision`).

## Speech-to-text of reels
- `POST /v1/transcriptions` (`TranscriptionService`): the phone sends the audio of an Instagram / Facebook reel
  (part `audio`, ≤ 15 MB, optional `language`), gets the text back synchronously and puts it into `raw.text` next to
  the caption before the upload. No capture contract change, no job: the capture's normal LLM cascade reads it. The
  phone leaves ingredients and steps empty when it has a transcript, so the heuristic fails and Haiku reads both.
  TikTok and YouTube Shorts need no call (the phone takes their auto-captions). The admin's social video switch
  (`GET /v1/client-config` `socialVideoMedia` false) stops the phone's audio / subtitle reading and these calls.
- Dictated recipes (app "Podyktuj przepis"): same endpoint, no server change. The app uploads a TEXT capture with an
  empty recipe and `raw.text` = `Recipe dictated by the user (automatic transcript):` + the text, and decides NEW
  right after the upload.
- Provider: Mistral `POST https://api.mistral.ai/v1/audio/transcriptions` (multipart `model`, `file`, `language`),
  model `voxtral-mini-transcribe-3` (alias of `-3-0`; the model card's `voxtral-mini-transcribe-latest` is 400
  `invalid_model` in the API, `GET /v1/models` lists the real ids), 0.0035 USD/min. Key `MISTRAL_API_KEY`; without it
  503 `transcription_unavailable`. Accepted audio formats are not documented beyond mp3/wav examples: the app sends
  AAC in MP4 (`audio/mp4`).
- Nothing is stored but a `transcription` row (status, model, bytes, seconds, latency, `cost_usd`); `LlmBudget`
  adds it to the household's month (the cost fuse), a used-up fuse is 429 `llm_budget_exceeded` before the call.
  Purged with the household. Provider 401/402 (no billing)/403/429/5xx/timeout → 503, other 4xx → 422
  `transcription_rejected`.
