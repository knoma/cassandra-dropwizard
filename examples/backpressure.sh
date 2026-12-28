#!/bin/sh
# Shows backpressure in GET /person/export/reactive: a slow client slows down the reads from Cassandra.
#
#   ./examples/backpressure.sh
#   ROWS=200000 RATE=1m ./examples/backpressure.sh
#   BASE=http://host:9000 ADMIN=http://host:9001 ./examples/backpressure.sh
#
# 1. Imports ROWS persons (last name BackpressureDemo) with ?ttlSeconds=TTL, so they delete themselves.
# 2. Downloads the reactive export with curl limited to RATE bytes/s, and every second prints how many rows the
#    client has next to how many the server has read from Cassandra and written (person-export.rows in /metrics).
#
# With backpressure the server stays a roughly constant number of rows ahead: what the TCP buffers between the two
# hold, a few MB. Without it, the server would read the whole table in the first second. That is also why ROWS must
# be well above those buffers (100,000 rows is about 13 MB); a small export fits in them entirely.
set -eu

BASE="${BASE:-http://localhost:9000}"
ADMIN="${ADMIN:-http://localhost:9001}"
ROWS="${ROWS:-100000}"
RATE="${RATE:-500k}"
TTL="${TTL:-900}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

server_rows() {
  curl -sS "$ADMIN/metrics" | grep -oE '"person-export\.rows":\{"count":[0-9]+' | grep -oE '[0-9]+$' || echo 0
}

echo "Importing $ROWS rows that expire after ${TTL}s..."
# Random version-4-style UUIDs from awk: no uuidgen per row. 10,000 rows per request (the import's limit).
awk -v rows="$ROWS" -v seed="$$" 'BEGIN {
  srand(seed)
  for (i = 0; i < rows; i++) {
    printf "{\"id\":\"%08x-%04x-4%03x-a%03x-%06x%06x\",\"firstName\":\"Row%d\",\"lastName\":\"BackpressureDemo\"}\n",
      int(rand() * 4294967296), int(rand() * 65536), int(rand() * 4096), int(rand() * 4096),
      int(rand() * 16777216), i, i
  }
}' | split -l 10000 - "$TMP/part."
for part in "$TMP"/part.*; do
  curl -sS -o /dev/null -w '' --fail -XPOST "$BASE/person/import?ttlSeconds=$TTL" \
    -H 'Content-Type: application/x-ndjson' --data-binary "@$part"
done

echo "Downloading $BASE/person/export/reactive at $RATE/s..."
echo
printf '%5s %15s %15s %12s\n' time "client rows" "server rows" ahead
before=$(server_rows)
curl -sSN --limit-rate "$RATE" "$BASE/person/export/reactive" -o "$TMP/out.ndjson" &
pid=$!
second=0
while kill -0 "$pid" 2>/dev/null; do
  sleep 1
  second=$((second + 1))
  client=$( [ -f "$TMP/out.ndjson" ] && wc -l < "$TMP/out.ndjson" || echo 0)
  server=$(( $(server_rows) - before ))
  printf '%4ds %15d %15d %12d\n' "$second" "$client" "$server" $((server - client))
done
wait "$pid"
echo
echo "Done. The $ROWS demo rows expire ${TTL}s after the import."
