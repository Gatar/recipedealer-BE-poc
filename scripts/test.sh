#!/usr/bin/env bash
# Backend tests with the flags the Claude Code sandbox needs; prints a short summary, the full output goes to
# target/test-run.log. Works the same outside the sandbox (needs a running Docker for Testcontainers).
#
#   scripts/test.sh                       whole suite (./mvnw verify)
#   scripts/test.sh AutoTagTest           one class; several: AutoTagTest HouseholdIsolationTest
#   scripts/test.sh 'AutoTagTest#tags*'   methods (surefire -Dtest syntax)
set -uo pipefail
cd "$(dirname "$0")/.."

tmp="${TMPDIR:-/tmp}"
log="target/test-run.log"
mkdir -p target
rm -rf target/surefire-reports

if [ $# -eq 0 ]; then
  goals=(verify)
else
  filter="$(IFS=,; echo "$*")"
  goals=(test "-Dtest=$filter" -Dsurefire.failIfNoSpecifiedTests=false)
fi

echo "Running ./mvnw ${goals[*]} (output in $log) ..."
./mvnw -B "${goals[@]}" "-DargLine=-Djava.io.tmpdir=$tmp" > "$log" 2>&1
status=$?
python3 scripts/test_summary.py target/surefire-reports "$log" "$status"
for pattern in "$@"; do
  class="${pattern%%#*}"
  if ! ls target/surefire-reports/TEST-*"${class//\*/}"*.xml > /dev/null 2>&1; then
    echo "WARNING: no test class matched '$pattern'"
  fi
done
exit "$status"
