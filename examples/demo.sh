#!/bin/sh
# Calls every endpoint once, printing each request and its status. Needs only curl.
#   ./examples/demo.sh                       # the app on localhost (docker compose up -d)
#   BASE=http://host:9000 ADMIN=http://host:9001 ./examples/demo.sh
# It removes the rows it creates when it finishes.
set -eu

BASE="${BASE:-http://localhost:9000}"
ADMIN="${ADMIN:-http://localhost:9001}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ID=0f9a7b1e-6d1c-4c51-9a55-2b7a3c9e0b01      # a person created by PUT/POST below
TTL_ID=0f9a7b1e-6d1c-4c51-9a55-2b7a3c9e0b02  # one that expires after 60s
IMPORTED=$(sed -n 's/.*"id":"\([^"]*\)".*/\1/p' "$HERE/persons.ndjson")

step() { printf '\n\033[1m== %s\033[0m\n' "$1"; }
call() { # call METHOD URL [curl args...]: prints the body and the status code
  method=$1 url=$2; shift 2
  printf '$ curl -X %s %s\n' "$method" "$url"
  curl -sS -X "$method" "$url" -w '\n-> %{http_code}\n' "$@"
}
json() { printf '{"id":"%s","firstName":"%s","lastName":"%s","email":"%s"}' "$@"; }

step "Health (admin port)"
call GET "$ADMIN/healthcheck"

step "PUT: upsert, always 201"
call PUT "$BASE/person" -H 'Content-Type: application/json' -d "$(json "$ID" Ada Lovelace ada@example.com)"

step "POST: create-only (INSERT ... IF NOT EXISTS). This id exists already, so 409 and the row is untouched"
call POST "$BASE/person" -H 'Content-Type: application/json' -d "$(json "$ID" Someone Else else@example.com)"

step "POST with ?ttlSeconds=60: the row expires by itself after a minute"
call POST "$BASE/person?ttlSeconds=60" -H 'Content-Type: application/json' -d "$(json "$TTL_ID" Temp Orary temp@example.com)"

step "GET one person"
call GET "$BASE/person/$ID"

step "Bulk import from NDJSON: Gatherers.mapConcurrent runs up to 16 writes at once (this file has 6 rows)"
call POST "$BASE/person/import" -H 'Content-Type: application/x-ndjson' --data-binary "@$HERE/persons.ndjson"

step "Import with a bad line: 400 naming the line, nothing written"
printf '%s\n%s\n' "$(json "$ID" Ada Lovelace ada@example.com)" '{"firstName":"no id"}' |
  call POST "$BASE/person/import" -H 'Content-Type: application/x-ndjson' --data-binary @-

step "SAI search by last name, case-insensitive: 'lovelace' finds 'Lovelace'"
call GET "$BASE/person/search?lastName=lovelace&limit=2"

step "Batch lookup: parallel reads, missing ids listed separately"
call GET "$BASE/person?ids=$ID,0f9a7b1e-6d1c-4c51-9a55-2b7a3c9e0a03,00000000-0000-0000-0000-000000000000"

step "One page of all persons"
call GET "$BASE/person/all?limit=3"

step "NDJSON export, paged (first 3 lines)"
printf '$ curl %s\n' "$BASE/person/export"
curl -sSN "$BASE/person/export" | head -3

step "NDJSON export, Reactive Streams with backpressure (first 3 lines)"
printf '$ curl %s\n' "$BASE/person/export/reactive?window=64"
curl -sSN "$BASE/person/export/reactive?window=64" | head -3

step "Count (cached, refreshed every 30s) and a fresh count"
call GET "$BASE/person/count"
call GET "$BASE/person/count?fresh=true"

step "Admin: recount now, then read the gauge and the driver's throttler and speculative-execution metrics"
call POST "$ADMIN/tasks/refresh-person-count"
printf '$ curl %s | grep ...\n' "$ADMIN/metrics"
curl -sS "$ADMIN/metrics" |
  grep -oE '"(persons\.count|s0\.throttling\.[a-z-]+|s0\.nodes\.[^"]+\.speculative-executions)":\{"(value|count)":[0-9]+' |
  sed 's/^"//; s/":{"/  /; s/":/ = /'

step "Cleanup: DELETE is 204 even for ids that don't exist"
for id in $ID $TTL_ID $IMPORTED; do
  curl -sS -o /dev/null -w "DELETE $id -> %{http_code}\n" -X DELETE "$BASE/person/$id"
done
