#!/bin/sh
# Shows backpressure in GET /person/export/reactive: a slow client slows down the reads from Cassandra.
#
# It runs against the demo app (keyspace cass_drop_demo), never the main table:
#   docker compose --profile demo up -d
#   ./examples/backpressure.sh            # load, watch, clean
#   ./examples/backpressure.sh load       # just load the rows (e.g. for java examples/ReactiveClient.java)
#   ./examples/backpressure.sh watch      # just the slow download
#   ./examples/backpressure.sh clean      # TRUNCATE the demo table
# Settings: ROWS (100000), RATE (curl --limit-rate, 500k), BASE/ADMIN (the demo app on 9100/9101),
# KEYSPACE (cass_drop_demo) and CASSANDRA_CONTAINER (cassandra) for the cleanup.
#
# watch prints, every second, how many rows the client has next to how many the server has read from Cassandra and
# written (person-export.rows in /metrics). With backpressure the server stays a roughly constant number of rows
# ahead: what the TCP buffers between the two hold, a few MB. That is why ROWS must be well above those buffers
# (100,000 rows is about 13 MB); a small export fits in them entirely and is read in the first second.
#
# Why TRUNCATE and a separate keyspace: deleted and expired rows become tombstones, which stay until gc_grace_seconds
# (10 days by default) has passed and a compaction runs. A full-table read that meets more than 100,000 of them
# fails. TRUNCATE removes the data files instead and leaves no tombstones.
set -eu

BASE="${BASE:-http://localhost:9100}"
ADMIN="${ADMIN:-http://localhost:9101}"
ROWS="${ROWS:-100000}"
RATE="${RATE:-500k}"
KEYSPACE="${KEYSPACE:-cass_drop_demo}"
CASSANDRA_CONTAINER="${CASSANDRA_CONTAINER:-cassandra}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

server_rows() {
  curl -sS "$ADMIN/metrics" | grep -oE '"person-export\.rows":\{"count":[0-9]+' | grep -oE '[0-9]+$' || echo 0
}

check_app() {
  if ! curl -sf -o /dev/null "$ADMIN/healthcheck"; then
    echo "No app at $ADMIN. Start the demo app with: docker compose --profile demo up -d" >&2
    exit 1
  fi
}

load() {
  check_app
  echo "Loading $ROWS rows into $KEYSPACE through $BASE/person/import..."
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
    curl -sS -o /dev/null --fail -XPOST "$BASE/person/import" \
      -H 'Content-Type: application/x-ndjson' --data-binary "@$part"
  done
}

watch() {
  check_app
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
}

clean() {
  echo "TRUNCATE $KEYSPACE.person"
  docker exec "$CASSANDRA_CONTAINER" cqlsh -e "TRUNCATE $KEYSPACE.person"
}

case "${1:-all}" in
  load) load ;;
  watch) watch ;;
  clean) clean ;;
  all)
    trap 'clean; rm -rf "$TMP"' EXIT # clean up even when interrupted
    load
    watch
    ;;
  *) echo "usage: $0 [load|watch|clean]" >&2; exit 2 ;;
esac
