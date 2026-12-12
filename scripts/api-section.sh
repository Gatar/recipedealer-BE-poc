#!/usr/bin/env bash
# Prints parts of docs/api.md (~80 KB) so a reader does not have to load the whole file.
#
#   scripts/api-section.sh                       list of sections and endpoints with line numbers
#   scripts/api-section.sh 'GET /v1/recipes'     sections whose heading contains the text (case-insensitive),
#                                                each up to the next heading of the same or a higher level
#   scripts/api-section.sh Conventions           also works for "##" sections (Conventions, Shared objects, ...)
set -euo pipefail
cd "$(dirname "$0")/.."
doc="docs/api.md"

if [ $# -eq 0 ]; then
  grep -n '^##' "$doc"
  exit 0
fi

awk -v q="$*" '
  function level(line) { match(line, /^#+/); return RLENGTH }
  /^##/ {
    if (on && level($0) <= lvl) on = 0
    if (!on && index(tolower($0), tolower(q)) > 0) { on = 1; lvl = level($0); found = 1; print "--- " FILENAME ":" NR }
  }
  on { print }
  END { if (!found) { print "no heading contains: " q > "/dev/stderr"; exit 1 } }
' "$doc"
