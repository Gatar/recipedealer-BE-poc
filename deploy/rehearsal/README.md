# Rehearsals of the accounts migration (V28)

Scripts for the two rehearsals of `../../../docs/accounts-simplification.md` §11, run on the server (copy this
folder and `../restore.sh` to `/srv/rehearsal/`). They print only counts and MD5 sums, never content.

- `checksums.sql`: the data the migration must not change. Part 1 hashes whole recipe, capture and photo tables
  (worker off); part 2 the default household's recipes, revisions, keys, tags, captures and files (also valid while
  the worker runs, e.g. right after the promotion).
- `devices-before.sql` / `devices-after.sql`: working devices and their token hashes before (`app_user`) and after
  (`person`) the migration, plus the consistency checks (every line `check: …|0`).
- `dress-rehearsal.sh <dump> <new image>`: restores a production dump into a disposable PostgreSQL on an internal
  Docker network, takes the checksums, starts the new backend on it (worker off, no keys, no mail), compares.
  Removes the containers, the network and the database volume afterwards.
- `rollback-rehearsal.sh <old image>`: stage only. Old backend on a fresh database seeded through the old API →
  dump → new backend migrates (checksums equal, old tokens work) → old backend refuses the migrated database →
  `restore.sh` with the dump → old backend works again (password login, old tokens, checksums) → stage back to the
  new backend and its own database.

Rollback order learned here: switch the app to the old image **before** running `restore.sh`. `restore.sh` only
restarts the existing app container, so with the new backend still in it the restored database is migrated again.
