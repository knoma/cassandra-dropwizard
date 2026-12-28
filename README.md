[![Build](https://github.com/knoma/cassandra-dropwizard/actions/workflows/build.yml/badge.svg)](https://github.com/knoma/cassandra-dropwizard/actions/workflows/build.yml)
# REST Webservice using Dropwizard and Cassandra
Simple REST web service using Dropwizard 5 and the Apache Cassandra Java driver 4.19, running on Java 25
virtual threads.

### Requirements
 - Cassandra 5.0+ (the last-name search uses a Storage-Attached Index)
 - Java 25
 - Curl
 - Docker

Apply the keyspace, table and SAI index from the [cql folder](src/main/resources/cql/db.cql). Every statement is
`IF NOT EXISTS`, so re-running it on an existing cluster just adds what is missing. The app prepares all its
queries at startup and refuses to start without the index. `docker compose up` applies this file through the
`cassandra-init` container.
```shell script
./cqlsh -f src/main/resources/cql/db.cql
```

Build the app with Gradle. The tests start a throwaway Cassandra with Testcontainers (this needs Docker), and the
build fails if line coverage drops below 90% (report: `build/reports/jacoco/test/html`).
```shell script
./gradlew clean build
```

To run the tests against a Cassandra that is already running (with the schema applied) instead:
```shell script
CASSANDRA_HOST=localhost CASSANDRA_PORT=9042 ./gradlew clean build
```

Start the service from the fat jar
```shell script
java -jar build/libs/cassandra-dropwizard-all.jar server config.yml
```

Check the health of the service (admin port)
```shell script
curl http://localhost:9001/healthcheck
```

Create or replace a person. Returns `201` with a `Location` header. `id` is required and `email` must be
valid; otherwise the response is `422`.
```shell script
curl -v -XPUT "localhost:9000/person" -H "Content-Type: application/json" -d '{"id": "66992983-af17-43ad-9fc9-b9a654a42d36", "firstName": "how", "lastName": "Ilove", "email": "jss@test.de"}'
```

Create a person only if the id is free (`INSERT ... IF NOT EXISTS`, a lightweight transaction). Returns `201`, or
`409` when the id exists, leaving the existing row untouched. `?ttlSeconds=N` makes the row expire on its own after
N seconds (0, the default, means never; at most 20 years).
```shell script
curl -v -XPOST "localhost:9000/person" -H "Content-Type: application/json" -d '{"id": "66992983-af17-43ad-9fc9-b9a654a42d36", "firstName": "how", "lastName": "Ilove", "email": "jss@test.de"}'
curl -v -XPOST "localhost:9000/person?ttlSeconds=60" -H "Content-Type: application/json" -d '{"id": "7d0d3c43-5f0b-4c0e-9d0e-2f0b8f6d1a10", "firstName": "Temp", "lastName": "Orary"}'
```

Get a single person (`404` if it doesn't exist)
```shell script
curl -v "localhost:9000/person/66992983-af17-43ad-9fc9-b9a654a42d36"
```

List persons one page at a time. `limit` is 1–1000 (default 100). The response is
`{"items": [...], "nextPageToken": "..."}`. Pass `nextPageToken` back as `pageToken` to get the next page;
it is `null` on the last page.
```shell script
curl -v "localhost:9000/person/all?limit=50"
curl -v "localhost:9000/person/all?limit=50&pageToken=<nextPageToken>"
```

Search by last name. The SAI index makes this case-insensitive and Unicode-normalized, so `lovelace` finds
`Lovelace`. Paged like `/person/all`.
```shell script
curl -v "localhost:9000/person/search?lastName=lovelace&limit=50"
```

Get several persons at once (up to 100 ids). The reads run in parallel. The response is
`{"items": [...], "missing": [...]}`, with items in the order requested.
```shell script
curl -v "localhost:9000/person?ids=66992983-af17-43ad-9fc9-b9a654a42d36,1b4e28ba-2fa1-11d2-883f-0016d3cca427"
```

Export every person as NDJSON (one JSON object per line). It streams a page at a time, so memory stays flat
however large the table is.
```shell script
curl -sN "localhost:9000/person/export" > persons.ndjson
```

The same export through the driver's Reactive Streams API. Rows are pulled with backpressure, at most `window`
(1–5000, default 256) at a time, and the response is flushed after each window. A slow client slows the reads from
Cassandra instead of filling memory.
```shell script
curl -sN "localhost:9000/person/export/reactive?window=500" > persons.ndjson
```

Import persons from NDJSON, the format the export writes (up to 10,000 lines). Every line is validated first;
a bad line gives `400` naming the line, and nothing is written. The writes are upserts, so an import can be re-run.
```shell script
curl -v -XPOST "localhost:9000/person/import" -H "Content-Type: application/x-ndjson" --data-binary @examples/persons.ndjson
```

Count persons. The count is refreshed in the background every 30s; `asOf` says when it was taken.
`?fresh=true` counts now, which scans the whole table.
```shell script
curl -v "localhost:9000/person/count"
curl -v "localhost:9000/person/count?fresh=true"
```

Delete a person. Returns `204`, including when the person doesn't exist.
```shell script
curl -v -XDELETE "localhost:9000/person/66992983-af17-43ad-9fc9-b9a654a42d36"
```

[examples/demo.sh](examples/demo.sh) calls every endpoint in turn and removes what it created:
```shell script
./examples/demo.sh                                            # app on localhost
BASE=http://host:9000 ADMIN=http://host:9001 ./examples/demo.sh
```

### Errors
Errors are JSON: `{"code": <status>, "message": "..."}`, except validation errors (`422`), which are `{"errors": ["..."]}`.
 - `400`: malformed JSON, an out-of-range `limit`/`window`/`ttlSeconds`, a missing `lastName`, a bad import line
   (`Line N: ...`), or a `pageToken` that wasn't issued by this service
 - `404`: unknown person, or an `id` that isn't a UUID
 - `409`: `POST /person` with an id that already exists
 - `422`: a body that fails validation (missing `id`, invalid `email`)
 - `503` (with `Retry-After`): Cassandra is unreachable, overloaded or short of replicas, the driver's request
   throttler is full, or the request ran past its deadline (`requestDeadline`, 3s); retry later
 - `500`: anything else (logged with an error ID that is also included in the response)

### Operations (admin port 9001)
 - `GET /metrics` includes:
   - `persons.count`: the background count
   - `person-responses.*` and `person-count-refresh.*`: the app's executors
   - `s0.*` and `s0.nodes.<host:port>.*`: the Cassandra driver's own metrics (requests, timeouts, connection pools)
 - `POST /tasks/refresh-person-count` recounts now.
 - Logs are plain text. For log shippers, `docker-compose.json-logs.yml` switches application and request logs to
   JSON (one object per line, ISO-8601 timestamps) using Dropwizard's `-Ddw.<path>` config overrides:
   `docker compose -f docker-compose.yml -f docker-compose.json-logs.yml up -d`

### How the async parts fit together
 - Every endpoint is non-blocking: the DAO returns `CompletionStage`s from the async Cassandra driver.
 - `AsyncCompletion` bounds each request by its deadline, then moves completion off the driver's I/O threads onto
   a virtual thread, so serializing a response never stalls other Cassandra requests.
 - Jetty serves requests on virtual threads (`server.enableVirtualThreads`), which is why the export can use plain
   blocking code to wait for each page.

### JDK 25 features
 - **`Gatherers.mapConcurrent`** (JDK 24+): `POST /person/import` writes with
   `persons.stream().gather(Gatherers.mapConcurrent(16, p -> { dao.save(p).toCompletableFuture().join(); ... }))`.
   Each write is plain blocking code on its own virtual thread, and at most 16 run at once, with no semaphore
   or hand-built future pipeline. Compare `GET /person?ids=`, which fans out with `CompletableFuture.allOf`.
   `PersonImportConcurrencyTest` checks the bound. See
   [PersonImportResource](src/main/java/com/knoma/web/resource/PersonImportResource.java).
 - **Compact object headers** (JEP 519): the Docker image, both compose files, `./gradlew run` and the tests run
   with `-XX:+UseCompactObjectHeaders`, so every object header is 8 bytes instead of 12. Each `Person` held in
   memory (a record, a UUID, three Strings) shrinks from about 245 to 212 bytes (13%) on JDK 25.0.5. Measure it
   yourself:
   ```shell script
   ./gradlew shadowJar
   java -XX:-UseCompactObjectHeaders -cp build/libs/cassandra-dropwizard-all.jar examples/CompactHeaders.java
   java -XX:+UseCompactObjectHeaders -cp build/libs/cassandra-dropwizard-all.jar examples/CompactHeaders.java
   ```
 - **Virtual threads**: Jetty serves every request on a virtual thread (`server.enableVirtualThreads`), and the
   response executor is a virtual-thread executor, so the export, import and reactive export can block cheaply.
 - **Records and pattern matching**: `Person` is a record mapped by the driver's mapper as an immutable entity, and
   the exception mappers use pattern-matching `switch`.

### Cassandra driver 4.19 features
 - **Storage-Attached Index** (Cassandra 5.0): `person_last_name_sai` in [db.cql](src/main/resources/cql/db.cql)
   lets `GET /person/search` filter on a non-key column without `ALLOW FILTERING`. The mapper query is
   `@Select(customWhereClause = "last_name = :lastName")` in [PersonDAO](src/main/java/com/knoma/web/dao/PersonDAO.java).
 - **Lightweight transactions and TTL**: `POST /person` uses `@Insert(ifNotExists = true, ttl = ":ttl")`, which
   returns whether the row was applied. That `Boolean` is what decides `201` or `409`. Don't mix LWTs and plain
   writes on the same rows when you need the LWT guarantee; `PUT` is the plain upsert.
 - **Request throttler**: `ConcurrencyLimitingRequestThrottler` in
   [application.conf](src/main/resources/application.conf) allows 256 requests in flight and queues up to 10,000.
   Beyond that the driver fails fast with `RequestThrottlingException`, which maps to `503`. Watch
   `s0.throttling.delay`, `s0.throttling.queue-size` and `s0.throttling.errors` in `/metrics`.
 - **Speculative executions**: `speculativeExecutionPolicy` in `config.yml`. If a replica hasn't answered a read
   within 100ms, the driver also asks the next one and uses whichever answers first (up to 2 extra). It applies
   only to statements marked idempotent, which here are the reads (`@StatementAttributes(idempotence = true)`).
   It needs more than one replica, so on a single node `s0.nodes.*.speculative-executions` stays 0.
 - **Reactive Streams**: `findAllReactive()` returns a `MappedReactiveResultSet<Person>`, a Reactive Streams
   `Publisher`. [BlockingSubscriber](src/main/java/com/knoma/web/async/BlockingSubscriber.java) bridges it to
   the blocking response stream, requesting rows one window at a time.
 - **Execution profiles**: the background count runs under the `full-scan` profile (10s timeout, no scan warning)
   via `@StatementAttributes(executionProfileName = "full-scan")`; everything else keeps the 2s default.
