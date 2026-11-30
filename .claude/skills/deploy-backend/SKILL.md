---
name: deploy-backend
description: Deploy the RecipeDealer backend to production (push to main → GitHub Actions build, test, deploy → verify on the VPS). Use when the user asks to deploy, ship, release or push the backend, or when backend work is finished and the user approved deploying it.
---

# Deploy the backend

Production is the household's real data. Deploy only when the user asked for it in this conversation.
Rules this skill relies on: `../../../../CLAUDE.md` ("Deployment order", "VPS and production",
"Claude Code permission pitfalls"). Every `git push`, `gh` and `ssh poc-vps` call below is a **standalone
command**: no `;`, `&&`, `|`, redirections or `$(...)`, or it falls into the sandbox and fails misleadingly.

## 1. Before pushing

Check and report each point; stop and ask if one fails.

- Working tree of `RecipeDealerBE-PoC` is clean and on `main` (`git -C RecipeDealerBE-PoC status`), and the
  commits to deploy are the ones the user expects (`git -C RecipeDealerBE-PoC log --oneline origin/main..main`).
- **Backward compatible with the app on the phones / tablet**: new fields and endpoints additive and optional;
  nothing the installed app sends or reads removed or renamed. If unsure, look at the diff of
  `src/main/java/**/*Controller.java` and DTOs against `origin/main`.
- An API change updated `docs/api.md` (and the Postman collection) in the same commit.
- A change to `capture-v1.json`: both copies identical
  (`cmp RecipeDealerAndroid/schema/capture-v1.json RecipeDealerBE-PoC/src/main/resources/schema/capture-v1.json`).
- A change to data collected, processors, retention or deletion updated `www/privacy.html`.
- A new Flyway migration: never an edited applied one (`git -C RecipeDealerBE-PoC diff --stat origin/main -- src/main/resources/db/migration`
  shows only added files).
- Optional, when the change is risky or CI was red last time: run the tests locally first (several minutes, run in
  the background): `cd RecipeDealerBE-PoC` then `./mvnw verify "-DargLine=-Djava.io.tmpdir=$TMPDIR"`.

## 2. Push

```bash
cd /Users/bartlomiejgatarski/Projekty/RecipeDealer/RecipeDealerBE-PoC
```
```bash
git push
```
(`git -C … push` does not match the allow rule and fails with `403 user denied`.)

## 3. Watch the run

1. Find the run of the pushed commit: `gh run list --repo Gatar/recipedealer-BE-poc --branch main --limit 3`
   (match the head SHA / title).
2. Wait for it, in the background (~50 s build + ~40 s deploy):
   `gh run watch <run-id> --repo Gatar/recipedealer-BE-poc --exit-status`.
3. **Check that the deploy job really ran**, a green run can hide a skipped deploy:
   `gh run view <run-id> --repo Gatar/recipedealer-BE-poc --json jobs --jq '.jobs[] | [.name, .conclusion] | @tsv'`
   Both `build` and `deploy` must be `success` (not `skipped`).
4. On failure: `gh run view <run-id> --repo Gatar/recipedealer-BE-poc --log-failed`, report the cause, do not
   retry blindly. A failed deploy may have left the old container running: check step 4 anyway.

## 4. Verify on the server

All checks through `ssh poc-vps` (the sandbox blocks direct network access):

- App answers inside the compose network: `ssh poc-vps /srv/recipedealer/app/wait-healthy.sh` → `app is up`.
- Containers and their age (app restarted just now): `ssh poc-vps 'docker compose -f /srv/recipedealer/app/compose.yaml ps'`.
- No errors since the start: `ssh poc-vps 'docker compose -f /srv/recipedealer/app/compose.yaml logs --since 5m app'`
  (look for `ERROR`, Flyway migration lines, stack traces).
- Caddy and TLS for the public names (goes through the VPS's own IP, so it does not prove the Hetzner firewall lets
  outside traffic in; 401 = app up, token missing):
  `ssh poc-vps 'curl -sS -o /dev/null -w "%{http_code}\n" https://api.recipedealer.com/v1/health'`
- Feature-specific check when the change has one (read-only calls; anything that writes uses unique test titles /
  URLs and is cleaned up afterwards, and destructive calls are asked first — the guard hook enforces this).

Never print `/srv/recipedealer/app/.env`, never run `docker compose config` there (it prints the secrets).

## 5. Report

Tell the user: commits deployed (short SHAs + titles), run URL, build / deploy job results, health and log check
results, and what was not verified (e.g. reachability from outside: the Android emulator against
`https://api.recipedealer.com`, or the user's own curl). If the app needs a new build for the feature, say that the
next step is the app (`release-apk` skill in `RecipeDealerAndroid`), now that the backend is live.
