#!/usr/bin/env bash
# Dress rehearsal of the accounts migration on a copy of production (docs/accounts-simplification.md §11).
#
#   dress-rehearsal.sh <production dump> <image of the new backend>
#
# Runs on the server, so the copy of the household's data never leaves it: a disposable PostgreSQL and the new
# backend in containers on an internal network (no ports, no internet), the dump restored into it, checksums and
# device counts before, the new backend started on it (Flyway migrates; job worker off, no API keys, no mail), the
# same queries after. Everything is removed at the end (the database volume too), also on failure. Prints only counts and MD5 sums.
# Exit 0 only when the checksums are identical, the device counts match and every consistency check is 0.
set -euo pipefail

[[ $# -eq 2 ]] || { echo "usage: dress-rehearsal.sh <dump> <image>" >&2; exit 2; }
dump=$(realpath "$1")
image=$2
here=$(cd "$(dirname "$0")" && pwd)
net=rd-rehearsal
db=rd-rehearsal-pg
app=rd-rehearsal-app
work=$(mktemp -d)
password=$(openssl rand -hex 16)

cleanup() {
    docker rm -f -v "$app" "$db" > /dev/null 2>&1 || true
    docker network rm "$net" > /dev/null 2>&1 || true
    rm -rf "$work"
}
trap cleanup EXIT
cleanup
mkdir -p "$work"

sql() {
    docker exec -i "$db" psql -U recipedealer -d recipedealer -v ON_ERROR_STOP=1 -qAt "$@"
}

echo "== disposable database from $(basename "$dump")"
docker network create --internal "$net" > /dev/null
docker run -d --name "$db" --network "$net" --memory 384m \
    -e POSTGRES_DB=recipedealer -e POSTGRES_USER=recipedealer -e POSTGRES_PASSWORD="$password" \
    -e POSTGRES_INITDB_ARGS="--encoding=UTF8 --locale=C.UTF-8" \
    -v "$dump:/rehearsal/database.dump:ro" postgres:18.6 > /dev/null
# TCP answers only once the init script's temporary server is gone
for _ in $(seq 1 60); do
    docker exec "$db" pg_isready -h 127.0.0.1 -U recipedealer -d recipedealer -q && break
    sleep 1
done
docker exec "$db" pg_restore -U recipedealer -d recipedealer --no-owner --exit-on-error /rehearsal/database.dump
echo "schema: V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"

echo "== before"
sql < "$here/checksums.sql" > "$work/before.txt"
sql < "$here/devices-before.sql" | tee "$work/devices-before.txt"

echo "== new backend: $image"
docker run -d --name "$app" --network "$net" --memory 900m \
    -e JAVA_OPTS="-Xmx512m -XX:+ExitOnOutOfMemoryError" \
    -e DB_URL="jdbc:postgresql://$db:5432/recipedealer" -e DB_USER=recipedealer -e DB_PASSWORD="$password" \
    -e AUTH_SECRET="$(openssl rand -hex 32)" -e RECIPEDEALER_WORKER_ENABLED=false \
    -e BLOB_DIR=/tmp/blobs -e BACKUP_DIR=/tmp/backups "$image" > /dev/null
started=false
for _ in $(seq 1 90); do
    if docker logs "$app" 2>&1 | grep -q "Started RecipeDealerApplication"; then
        started=true
        break
    fi
    [[ "$(docker inspect -f '{{.State.Running}}' "$app")" == "true" ]] || break
    sleep 2
done
docker logs "$app" 2>&1 | grep -E "Migrating schema|Successfully applied" | sed 's/.*: //'
errors=$(docker logs "$app" 2>&1 | grep -cE " ERROR |Exception" || true)
if [[ $started != true ]]; then
    echo "FAILED: the new backend did not start" >&2
    docker logs --tail 60 "$app" >&2
    exit 1
fi
echo "started, ERROR or exception lines in its log: $errors"
echo "schema: V$(sql -c 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"

echo "== after"
sql < "$here/checksums.sql" > "$work/after.txt"
sql < "$here/devices-after.sql" | tee "$work/devices-after.txt"
docker stop "$app" > /dev/null

echo "== result"
ok=true
cat "$work/before.txt"
if diff "$work/before.txt" "$work/after.txt"; then
    echo "checksums: identical ($(wc -l < "$work/before.txt") lines)"
else
    echo "checksums: DIFFERENT (lines above)"
    ok=false
fi
if [[ "$(grep '^live devices' "$work/devices-before.txt")" == "$(grep '^live devices' "$work/devices-after.txt")" ]]; then
    echo "devices and tokens: identical"
else
    echo "devices and tokens: DIFFERENT"
    ok=false
fi
if grep '^check:' "$work/devices-after.txt" | grep -qv '|0$'; then
    echo "consistency: a check is not 0"
    ok=false
fi
[[ $errors -eq 0 ]] || { echo "the backend logged errors"; ok=false; }
[[ $ok == true ]] && echo "DRESS REHEARSAL PASSED" || { echo "DRESS REHEARSAL FAILED"; exit 1; }
