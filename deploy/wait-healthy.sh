#!/usr/bin/env bash
# Waits until the app of the stack in this directory answers (401 from /v1/health without a token means it is up).
# Asks the app container itself (the image has curl), so it works for production and stage alike.
set -uo pipefail
cd "$(dirname "$0")"
for _ in $(seq 1 30); do
    code=$(docker compose exec -T app curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/v1/health)
    if [[ "$code" == "401" ]]; then
        echo "app is up"
        exit 0
    fi
    sleep 5
done
echo "app did not come up" >&2
docker compose logs --tail 100 app >&2
exit 1
