#!/bin/sh
set -e

CASSANDRA_HOST="${CASSANDRA_HOST:-cassandra}"
CASSANDRA_PORT="${CASSANDRA_PORT:-9042}"
CQL_USER="${CQL_USER:-cassandra}"
CQL_PASS="${CQL_PASS:-cassandra}"

echo "[cassandra-init] Waiting for Cassandra to accept connections at $CASSANDRA_HOST:$CASSANDRA_PORT..."

# Wait until 'describe cluster' succeeds
until cqlsh "$CASSANDRA_HOST" "$CASSANDRA_PORT" -u "$CQL_USER" -p "$CQL_PASS" -e "describe cluster" > /dev/null 2>&1; do
  echo "[cassandra-init] Cassandra not yet available... retrying in 5s"
  sleep 5
done

echo "[cassandra-init] Cassandra is available. Running schema initialization..."

# db.cql is the same file the tests load with Testcontainers. It is applied to the main keyspace and to the one the
# demo app uses (docker compose --profile demo), so both have the same table and SAI index.
for keyspace in cass_drop cass_drop_demo; do
  sed "s/cass_drop/$keyspace/g" /db.cql | cqlsh "$CASSANDRA_HOST" "$CASSANDRA_PORT" -u "$CQL_USER" -p "$CQL_PASS"

  # cqlsh carries on after a failed statement, so check the result instead of trusting the exit code.
  # The app prepares its search query at startup and won't start without this index.
  if ! cqlsh "$CASSANDRA_HOST" "$CASSANDRA_PORT" -u "$CQL_USER" -p "$CQL_PASS" \
      -e "SELECT index_name FROM system_schema.indexes WHERE keyspace_name='$keyspace' AND table_name='person'" \
      | grep -q person_last_name_sai; then
    echo "[cassandra-init] ERROR: index $keyspace.person_last_name_sai is missing (needs Cassandra 5.0+)" >&2
    exit 1
  fi
done

echo "[cassandra-init] Schema created successfully."
echo "[cassandra-init] Cassandra initialization complete."