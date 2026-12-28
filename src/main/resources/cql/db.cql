-- db.cql
CREATE KEYSPACE IF NOT EXISTS cass_drop
WITH replication = {'class': 'SimpleStrategy', 'replication_factor': '1'}
AND durable_writes = true;

CREATE TABLE IF NOT EXISTS cass_drop.person (
    id UUID PRIMARY KEY,
    email TEXT,
    first_name TEXT,
    last_name TEXT
);

-- Storage-Attached Index (Cassandra 5.0+) for GET /person/search?lastName=...
-- Lets the query filter on a non-key column without ALLOW FILTERING; matching ignores case and Unicode form.
CREATE INDEX IF NOT EXISTS person_last_name_sai ON cass_drop.person (last_name) USING 'sai'
WITH OPTIONS = {'case_sensitive': false, 'normalize': true};
