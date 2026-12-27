# Backend decisions log

History behind `.claude/rules/*.md`: when and why decisions were taken, measurements, comparisons and rejected
options. The rules hold the current state; read this only when the reason or the history of a decision matters
(e.g. before reversing one). Newer entries at the bottom of each section. Added here instead of the rules from
2026-12-12.

## LLM (`llm.md`)
- 2026-10-28: LLM extraction agreed (cascade heuristic → Haiku → Sonnet; task prompt `docs/add-llm-prompt.txt`).
- 2026-10-28 (user): no prompt rule to derive ingredients from the steps; it would push the model to make
  ingredients up. Sonnet handles recipes without an ingredient list.
- 2026-10-28: dish photos. First box tested on cookbook photos: often too tall or cut, hence the second look. Asked
  for the rotation in degrees or for the direction of the letters instead of picking a turned version, Haiku and
  Sonnet both got sideways pages wrong (Sonnet: 2 of 2 on one page). User: a later run that finds no dish keeps the
  earlier cut-out.
- 2026-10-28 (user): a new reading must not lose the photo (single candidate keeps `recipe.images`).
- 2026-11-03: the phone's own recipe fields added to the input (`LlmInputBuilder.phoneRecipe`): Readability left the
  recipe card out on allrecipes, so a re-read found nothing.
- 2026-12-01 (user): the heuristic needs ≥2 ingredients and ≥2 steps; one of each is a misread, "even tea takes water
  and tea".
- 2026-12-01: prompt p6, compared with p5 on 18 real captures as `haiku:p6`. Source kind in the input, rules per kind
  at the user's request: an advert listing products is `incomplete` ("most people save a post from its title and
  picture").
- 2026-12-01: prompt p7 current, compared with p6 on the 28 regression cases (`haiku:p7` as the draft). Reason: Haiku
  p6 kept the coconut milk of the Gemini curry (regression case `ai-gemini-curry`).
- 2026-12-01 (user): speech-to-text with Mistral Voxtral, chosen over Groq and self-hosted whisper.cpp. Price
  0.0035 USD/min from the model card (2026-12-01). AAC in MP4 (`audio/mp4`) was unverified against the real API until
  the first production call.
- 2026-12-02: dictated recipes in the app ("Podyktuj przepis"), no server change.
- 2026-12-08: device retry of a failed reading limited to `needs_attention` with `RETRYABLE` reasons (before: any).
- 2026-12-11 (user): a `MANUAL` capture never goes to an AI.
- 2026-12-12 (user): social video media stays on the phone (one app version for the store and the household);
  admin switch `social_video_media_disabled` + public `GET /v1/client-config` (no token: Google's reviewers test
  in preview mode) turns it off in every app that reads it, for a Google Play objection; then a release without that
  code. Server-side extraction was tried first (yt-dlp container on the VPS, meta-repo
  `experiments/server-media-extraction/`): Instagram, Facebook and TikTok work from the server's IP (caption +
  audio-only track, 1–3 s, 5 parallel = 68 % of one core, 88 MB), YouTube is blocked by its bot check for every
  client, IPv4 / IPv6, with PO tokens. Rejected: a single IP gets blocked by Meta / TikTok at volume, phones spread
  the requests over home IPs. The privacy policy names what is read (caption, what is said in the video) and Mistral,
  without the mechanism.
- 2026-12-17 (release tests, D3-7 / D4-5): AI chats' page images are logos, never the dish: dropped on the server and
  the phone, so such recipes get a sketch. The sketch delay went from 15 to 5 minutes (testers took a 7-minute wait
  for a missing sketch).
- 2026-12-26 (user): handwritten recipes are read by Sonnet, and the cascade's Sonnet goes from 5.5 to 5.6 (same token
  prices). Measured on four handwritten family recipes, 94 facts, 3 runs per variant (meta-repo, local only:
  `experiments/hand-written-hard/`; reference reading by Opus 5.6): Haiku 5.5 73-78 % with every prompt (p7,
  transcription first, rules for corrections and mixed layout), image size (1600 / 2212 px, two tiles), with or without
  the phone's OCR text and with effort high; Sonnet 5.5 85 %; Sonnet 5.6 99-100 % with the unchanged p7, about
  0.02 USD per recipe. Haiku's answers were complete, so validation never escalated them. The flag `handwritten`
  (p10 = p7 + rule 16) was right in 51 of 51 Haiku readings (4 handwritten, 6 printed photos / screenshots, 7 PDFs,
  3 runs each). Regression cases `image-handwritten-sernik-owocowy`, `image-handwritten-sernik-wiedenski`.
- 2026-12-27 (user): alarm by e-mail when the Anthropic credit is used up (prepaid, no auto-reload; it would have
  stopped AI for every household silently). The credit error was classified as `REJECTED` until then: the docs list 402
  `billing_error`, but an empty balance is a 400 `invalid_request_error` (docs give only the message; status and type
  from public reports of the response body). The incident lives in `admin_alarm`, not in memory (restarts). Waiting
  captures stay a manual re-read (user's choice over an automatic resume).

## Tags and translation (`tags-translation.md`)
- 2026-12-26: starter tag catalog for new households (user). Until then a new household had no tags, so automatic
  tagging never ran there (6 of 7 production households). 82 tags from the default household's catalog plus common
  gaps; short titles, because long ones are cut in the app's filter (user).
- 2026-10-25: tags agreed (two levels, catalog order = user's order).
- 2026-11-03: tagging of new recipes agreed. `t2` (user) after `t1` over-tagged on production: 11 tags on
  guacamole, "American" for an American website. Haiku effort `high` (user). Compared on 5 web recipes with `t2`:
  `low` $0.00038 / 1.9 s per recipe with 4 wrong tags (a cheesecake tagged soup and no-bake), `medium` $0.00051 /
  3.2 s and `high` $0.00057 / 3.6 s without wrong tags (`high` adds obvious meal tags `medium` sometimes skips).
- 2026-11-03: translation agreed. User: a re-read must not undo the translation; never translate content already in
  the target language or without a language (a model can only spoil it); cups / spoons never converted (no
  guessing, only arithmetic).

## Data lifecycle (`data-lifecycle.md`)
- 2026-10-24: recipe photos from the phone, option a (blob ref in the content), built 2026-11-03. Rejected: a
  `data:` URI (bloats every sync). User, 2026-11-03: camera photos of several MB must not fill the storage
  (re-encode).
- 2026-10-26: backups agreed. Later option, not decided: off-site copies (restic to a Hetzner Storage Box / Object
  Storage).
- 2026-12-17 (user): server upkeep automated (README "Server updates and hardening"). The server had run 56 days
  on an old kernel: security updates installed, but nothing rebooted. Now nightly upgrades incl. Docker CE and an
  automatic 04:00 UTC reboot when needed, accepting a minute of downtime at night over unpatched kernels. Left to the
  user: Livepatch / Ubuntu Pro (needs the user's token). Rejected: restricting SSH by IP (GitHub Actions deploys from changing
  addresses). fail2ban kept gentle (user: must not lock themself out; works over Play 5G with a shared CGNAT IP, so
  no `ignoreip`): 10 failures / 10 min, ban 10 min up to 1 h instead of 5 / 1 h up to a week.
- 2026-10-27: web photos agreed.
- 2026-10-28 (user): capture deletion, e.g. an invoice shared by mistake. PDF photos built the same day.
- 2026-11-27: permanent deletion agreed (user: deleted means gone for good). A manual dump before the switch is in
  `/srv/recipedealer/manual-backups/pre-hard-delete-2026-11-27/`. Photo storage as WebP from the same day (JPEG
  ≤ 1600 px before; PDF photos too); older revisions no longer keep their photos since then.
- 2026-12-08: originals cleanup (stage 2 of `../docs/accounts-simplification.md` §14 "Przechowywanie"); until then
  phone attachments were kept while their recipe existed. Reason: the "re-read with AI" button left the app
  (2026-12-02); 7 days cover "try again" and an admin reprocessing to fix our mistake. Upload limits in the same
  stage.
- 2026-12-09: originals mode `delete` became the default. The dry run of 2026-12-09 04:30 was reviewed: stage listed
  the one decided capture of "Testowy" older than 7 days (a 2.9 MB PDF), skipped its waiting one; production listed
  nothing (all 17 originals, 11 MB, belong to the default household).
- 2026-12-11 (stage 8, V32): households are purged only after the restore period. Deviation from the plan's
  "treści przechwyceń at once" (told the user): the capture body of applied captures waits for the purge with its
  recipe (immutable rows).
- 2026-12-15 (V35, plan `../docs/crash-reporting.md`): crash reports through our own endpoint, no third-party SDK
  (Crashlytics, Sentry, ACRA, self-hosted GlitchTip rejected by the user: no new integration or processor). Reports
  carry the source URL, capture / recipe ids and exception messages (user: they matter for debugging; the server
  already holds them), not recipe text. Anonymous reports accepted (preview mode, first-run crashes) with a per
  address and a global cap; not part of the household export (technical data; the admin looks them up per household
  or device on request); deleted at once with the device, person or household, otherwise after 90 days.
- 2026-12-18 (V37, user, plan `../docs/feedback.md`): feedback from the app, typed or spoken. Voice goes through the
  existing `POST /v1/transcriptions` and the user corrects the text before sending (a separate voice endpoint that
  transcribes and stores at once was rejected: no preview, a second audio path). Not anonymous (user: with many
  testers the admin must know whom to ask). Deleted with the person or the household at once, kept 180 days, part of
  the household export, transcription cost counts towards the household's fuse, no e-mail notification (the admin
  reads the dashboard). Built before the first Play Store closed test (user: testers try the app within hours and
  forget feedback later). `file-size-threshold` for in-memory multipart rejected by Claude: global for photo / PDF
  uploads with a 1 GB heap and `ExitOnOutOfMemoryError`; the temp file lives only for the request.

## Accounts (`accounts-households.md`)
- 2026-11-25 (stage 2.5): admin dashboard agreed. User: views of everything but edits only through specific
  actions.
- 2026-12-08 (stage 1 of `../docs/accounts-simplification.md` §14): plans, limits and the AI ledger. The
  new-household template (40 recipes, fuse 1.00 USD) is what households had before; the first deploy re-read old
  `LLM_BUDGET_EXCEEDED` captures of households that were allowed again. `captures_per_day` enforced from stage 2,
  `devices` from stage 4.
- 2026-12-09 (stage 4, V28): accounts rebuild, the spec's [D] decisions in code. No compatibility with app 1.x: the
  old account endpoints went (404), backend and app shipped together (stage 5), the default household's data had to
  stay unchanged. The 1.x HouseholdView fields `recipeLimit`, `llmBudgetUsd`, `llmSpentUsd` went with it. Since the
  rebuild the admin assigns no logins or owners.
- 2026-12-11 (stage 7, V30): restore keys chosen over Block Store: Google Play requires sign-in restoration from
  April 2027 and counts Block Store only for integrations live by 2026-09-30. The stage-4 restore secret (Block
  Store) was removed the same day (V31).
- 2026-12-11 (stage 8, V32): household deletion with a 30-day restore.
- 2026-12-13 (user, `../docs/play-store-app.md` §5): a fixed e-mail address and code for Google Play reviewers
  instead of a ready household or a Gmail account (Google often stops a new device's Gmail login with 2-step
  verification). One address only (Claude's proposal over "any address with the code": a smaller opening), the code
  only in the server's environment and Play Console, off by default behind an admin switch; brute force is bounded
  by the existing wrong-code limits (15 per address a day).
- 2026-12-17 (release tests 2026-12-16, D3-6): promoting the backup login swaps the roles instead of retiring the
  old primary (user's choice over a switch in the confirmation dialog); the owner removes it by hand if wanted.
- 2026-12-17 (user): minimum age stays 16 (terms §5, privacy §9), but a younger person can be a Member with a
  parent's or guardian's consent (household apps have children in the household); only someone aged 16+ can own or
  be handed the household. No age check in code: the clause is the rule.
- 2026-12-27 (user): tester households are ticked by hand in the dashboard: over a third of the production households
  are Google's testers, which made a measurement of new users misleading. Not in the household export or the privacy
  policy: an admin's label, nothing collected from the user.
