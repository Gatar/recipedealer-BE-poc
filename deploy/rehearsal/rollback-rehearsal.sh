#!/usr/bin/env bash
# Rollback rehearsal of the accounts migration on stage (docs/accounts-simplification.md §11, "Plan wycofania").
#
#   rollback-rehearsal.sh <image of the old backend>      e.g. recipedealer-app:latest (what production runs)
#
# Stage only (/srv/recipedealer-stage, test data). Plays the whole switch and its rollback:
#   0. saves the current stage database (new schema) and image;
#   1. old backend on a fresh database of the old schema, seeded through the old API (a household with an owner and a
#      member, a recipe from a capture);
#   2. "before the promotion": a dump and the checksums;
#   3. promotion: the new backend migrates; checksums identical, old tokens keep working;
#   4. rollback, step A: the old backend refuses the migrated database (Flyway: unknown applied migration);
#   5. rollback, step B: restore.sh with the dump of step 2 starts the old backend on it;
#   6. after the rollback: checksums as in step 2, password login and old tokens work, the recipe is there;
#   7. stage back to the new backend and the database of step 0.
# The image switch has to come before the restore: restore.sh only restarts the existing app container, so with the
# new backend still in it the restored database would be migrated again.
set -euo pipefail

[[ $# -eq 1 ]] || { echo "usage: rollback-rehearsal.sh <old image>" >&2; exit 2; }
old_image=$1
here=$(cd "$(dirname "$0")" && pwd)
stage=/srv/recipedealer-stage
app_dir=$stage/app
url=https://stage.recipedealer.com
new_image=recipedealer-app:stage-new
stamp=$(date -u +%Y%m%dT%H%M%SZ)
current_dump=rollback-rehearsal-$stamp-current.dump
before_dump=rollback-rehearsal-$stamp-before.dump
work=$(mktemp -d)
cd "$app_dir"

pg() { docker compose exec -T postgres "$@"; }
sql() { pg psql -U recipedealer -d recipedealer -v ON_ERROR_STOP=1 -qAt "$@"; }
step() { echo; echo "== $*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }
use_image() {
    docker tag "$1" recipedealer-app:stage
    docker compose up -d --no-build --force-recreate app 2>&1 | grep -v "^ Container" || true
}
# json <python subscript>: a field of the JSON on stdin, empty when it is missing (expect then shows the answer)
json() { python3 -c "import json,sys; d=sys.stdin.read(); exec('try: print(json.loads(d)'+sys.argv[1]+')\nexcept Exception: print()')" "$1"; }
call() {
    # call <method> <path> [token] [json]: prints the body, the status in $work/status
    local args=(-sS -X "$1" -o "$work/body" -w '%{http_code}')
    [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
    [[ -n "${4:-}" ]] && args+=(-H "Content-Type: application/json" --data "$4")
    curl "${args[@]}" "$url$2" > "$work/status"
    cat "$work/body"
}
status() { cat "$work/status"; }
expect() { [[ "$(status)" == "$1" ]] || fail "$2: HTTP $(status), expected $1: $(head -c 300 "$work/body")"; }

on_exit() {
    local code=$?
    rm -rf "$work"
    if [[ $code -ne 0 ]]; then
        echo >&2
        echo "Stage is in the middle of the rehearsal. Back to the new backend and the database of step 0:" >&2
        echo "  docker tag $new_image recipedealer-app:stage && cd $app_dir && docker compose up -d --no-build --force-recreate app" >&2
        echo "  APP_DIR=$app_dir DATA_DIR=$stage $here/restore.sh $stage/dumps/$current_dump --yes" >&2
    fi
}
trap on_exit EXIT

step "0. save the current stage database and image"
docker image inspect "$old_image" > /dev/null || fail "no image $old_image"
docker tag recipedealer-app:stage "$new_image"
pg pg_dump -U recipedealer -d recipedealer --format=custom --file="/dumps/$current_dump"
echo "saved $stage/dumps/$current_dump (schema V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success'))"

step "1. old backend ($old_image) on a fresh database"
docker compose stop app > /dev/null 2>&1
pg dropdb -U recipedealer --force recipedealer
pg createdb -U recipedealer -O recipedealer recipedealer
use_image "$old_image"
./wait-healthy.sh
echo "schema V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
suffix=$(openssl rand -hex 3)
owner_name="Rollback-$suffix"
password=$(openssl rand -hex 12)
owner_token=$(call POST /v1/auth/households "" "{\"householdName\": \"Rollback $suffix\", \"userName\": \"$owner_name\",
    \"password\": \"$password\", \"deviceName\": \"Pixel\", \"email\": \"rollback-$suffix@test.recipedealer.com\"}" | json "['token']")
expect 201 "household"
code=$(call POST /v1/household/invitations "$owner_token" | json "['code']")
expect 201 "invitation"
member_token=$(call POST /v1/auth/join "" "{\"invitationCode\": \"$code\", \"userName\": \"Member-$suffix\",
    \"password\": \"$password\", \"deviceName\": \"Tablet\"}" | json "['token']")
expect 201 "join"
capture=$(python3 -c "import uuid; print(uuid.uuid4())")
sed "s/3f6c1a52-8a0e-4c5e-9a43-2a1f0d6b7c11/$capture/" "$here/web-capture.json" > "$work/capture.json"
curl -sS -o /dev/null -w '%{http_code}' -X PUT -H "Authorization: Bearer $owner_token" \
    -F "capture=@$work/capture.json;type=application/json" "$url/v1/captures/$capture" > "$work/status"
expect 201 "capture"
for _ in $(seq 1 60); do
    state=$(call GET "/v1/captures/$capture" "$owner_token" | json "['status']")
    [[ "$state" == done ]] && break
    sleep 2
done
[[ "$state" == done ]] || fail "capture is $state, not done"
recipes=$(call GET "/v1/captures/$capture" "$owner_token" | json "['recipes'].__len__()")
echo "seeded: owner $owner_name, a member, $recipes recipe(s) from capture $capture"

step "2. before the promotion: dump and checksums"
pg pg_dump -U recipedealer -d recipedealer --format=custom --file="/dumps/$before_dump"
sql < "$here/checksums.sql" > "$work/before.txt"
sql < "$here/devices-before.sql" | tee "$work/devices-before.txt"

step "3. promotion: the new backend migrates"
use_image "$new_image"
./wait-healthy.sh
echo "schema V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
sql < "$here/checksums.sql" > "$work/promoted.txt"
diff "$work/before.txt" "$work/promoted.txt" > /dev/null || fail "checksums changed by the migration"
echo "checksums: identical"
sql < "$here/devices-after.sql" | tee "$work/devices-after.txt"
[[ "$(grep '^live devices' "$work/devices-before.txt")" == "$(grep '^live devices' "$work/devices-after.txt")" ]] \
    || fail "devices or tokens changed"
name=$(call GET /v1/me "$member_token" | json "['personName']")
expect 200 "old token on the new backend"
echo "old member token works on the new backend (person $name)"
call POST /v1/auth/login "" "{\"userName\": \"$owner_name\", \"password\": \"$password\", \"deviceName\": \"Laptop\"}" > /dev/null
expect 404 "the old login must be gone"
echo "old password login: 404"

step "4. rollback A: the old backend must refuse the migrated database"
use_image "$old_image"
refused=false
for _ in $(seq 1 40); do
    if docker compose logs app 2>&1 | grep -qiE "validate failed|not resolved locally"; then
        refused=true
        break
    fi
    sleep 3
done
docker compose logs app 2>&1 | grep -iE "validate failed|not resolved locally" | head -2 | sed 's/.*\] //' || true
[[ $refused == true ]] || fail "the old backend did not refuse the migrated database"
curl -sS -o /dev/null -w '%{http_code}' "$url/v1/health" > "$work/status" || true
echo "old backend refused to start (stage answers HTTP $(status) meanwhile)"

step "5. rollback B: restore the dump of step 2"
APP_DIR=$app_dir DATA_DIR=$stage "$here/restore.sh" "$stage/dumps/$before_dump" --yes

step "6. after the rollback"
echo "schema V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
sql < "$here/checksums.sql" > "$work/rolled-back.txt"
diff "$work/before.txt" "$work/rolled-back.txt" > /dev/null || fail "checksums differ from step 2"
echo "checksums: as before the promotion"
# another device name: the name of a working device would replace that device's token
call POST /v1/auth/login "" "{\"userName\": \"$owner_name\", \"password\": \"$password\", \"deviceName\": \"Laptop\"}" > /dev/null
expect 201 "password login after the rollback"
user=$(call GET /v1/me "$member_token" | json "['userName']")
expect 200 "old member token after the rollback"
call GET "/v1/captures/$capture" "$owner_token" > /dev/null
expect 200 "capture after the rollback"
echo "password login 201, old token works (user $user), the capture and its recipe are there"

step "7. stage back to the new backend and the database of step 0"
use_image "$new_image"
APP_DIR=$app_dir DATA_DIR=$stage "$here/restore.sh" "$stage/dumps/$current_dump" --yes
echo "schema V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
docker rmi "$new_image" > /dev/null
rm -f "$stage/dumps/$before_dump" "$stage/dumps"/pre-restore-*.dump
echo
echo "ROLLBACK REHEARSAL PASSED (stage database of step 0 kept in $stage/dumps/$current_dump)"
