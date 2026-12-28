[![Build](https://github.com/knoma/cassandra-dropwizard/actions/workflows/build.yml/badge.svg)](https://github.com/knoma/cassandra-dropwizard/actions/workflows/build.yml)

# cassandra-dropwizard

A small REST service for `person` records, built to show what a modern Dropwizard service on Cassandra looks like:
**Dropwizard 5**, the **Apache Cassandra Java driver 4.19**, **Cassandra 5.0** and **Java 25**.

Every endpoint is non-blocking or runs on virtual threads, and each one demonstrates something specific:
lightweight transactions, SAI indexes, Reactive Streams, `Gatherers.mapConcurrent`, compact object headers, an AOT
cache, request deadlines, driver throttling, metrics and more.

- [Quick start](#quick-start)
- [Architecture](#architecture)
- [API](#api)
- [How it works](#how-it-works)
- [JDK 25 features](#jdk-25-features)
- [Cassandra and driver features](#cassandra-and-driver-features)
- [Docker](#docker)
- [Operations](#operations)
- [Development](#development)

## Quick start

You need Docker. This starts Cassandra, creates the schema, then builds and starts the app:

```shell
docker compose up -d --build
```

The first start takes a minute or two while Cassandra boots. Then:

```shell
curl localhost:9001/healthcheck          # admin port
./examples/demo.sh                       # calls every endpoint once, then removes what it created
```

| Port | What |
|---|---|
| `9000` | the API |
| `9001` | admin: health checks, metrics, tasks |
| `9041` | Cassandra (CQL), mapped from the container's 9042 |

## Architecture

```mermaid
flowchart LR
    client([HTTP client])
    subgraph app["Dropwizard app · JDK 25"]
        jetty["Jetty :9000<br/>virtual threads"]
        res["Jersey resources<br/>person · search · import · export · count"]
        async["AsyncCompletion<br/>deadline + thread hop"]
        dao["PersonDAO<br/>driver object mapper"]
        driver["Cassandra driver 4.19<br/>throttler · speculative executions"]
        monitor["PersonCountMonitor<br/>recounts every 30s"]
        admin["Admin :9001<br/>healthcheck · metrics · tasks"]
    end
    cass[("Cassandra 5.0<br/>cass_drop.person<br/>+ SAI index")]

    client --> jetty --> res --> dao --> driver --> cass
    res -.-> async
    monitor --> dao
    driver -. metrics .-> admin
    monitor -. gauge .-> admin
```

| Piece | Where |
|---|---|
| Application, Guice wiring | [`WebApp`](src/main/java/com/knoma/web/WebApp.java), [`MainModule`](src/main/java/com/knoma/web/MainModule.java) |
| REST resources | [`resource/`](src/main/java/com/knoma/web/resource) |
| Data access (driver mapper) | [`PersonDAO`](src/main/java/com/knoma/web/dao/PersonDAO.java) |
| Deadlines, Reactive Streams bridge | [`async/`](src/main/java/com/knoma/web/async) |
| Background count, admin task | [`count/`](src/main/java/com/knoma/web/count) |
| Error → HTTP status mapping | [`errors/`](src/main/java/com/knoma/web/errors) |
| Schema | [`db.cql`](src/main/resources/cql/db.cql) |
| Config | [`config.yml`](config.yml), [`application.conf`](src/main/resources/application.conf) (driver settings) |

## API

| Method | Path | What | Success |
|---|---|---|---|
| `PUT` | `/person` | create or replace (upsert) | `201` + `Location` |
| `POST` | `/person[?ttlSeconds=N]` | create only if the id is free, optionally expiring | `201` + `Location`, `409` if it exists |
| `GET` | `/person/{id}` | one person | `200`, `404` |
| `DELETE` | `/person/{id}` | delete | `204`, also when absent |
| `GET` | `/person?ids=a,b,…` | up to 100 persons, read in parallel | `200` |
| `GET` | `/person/all[?limit&pageToken]` | one page of all persons | `200` |
| `GET` | `/person/search?lastName=…[&limit&pageToken]` | by last name, case-insensitive | `200` |
| `GET` | `/person/export[?pageSize]` | everyone, as NDJSON | `200` |
| `GET` | `/person/export/reactive[?window]` | everyone, as NDJSON, via Reactive Streams | `200` |
| `POST` | `/person/import[?ttlSeconds=N]` | upsert persons from NDJSON, optionally expiring | `200` |
| `GET` | `/person/count[?fresh=true]` | number of persons | `200` |

A person is `{"id": "<uuid>", "firstName": "…", "lastName": "…", "email": "…"}`. Only `id` is required, and `email`
must be a valid address. `PUT` and `POST` answer `201 Created` with the person in the body and its URL in the
`Location` header, for example `Location: http://localhost:9000/person/66992983-af17-43ad-9fc9-b9a654a42d36`.

### Create, read, delete

```shell
# Upsert: always 201, replaces an existing row
curl -XPUT localhost:9000/person -H 'Content-Type: application/json' \
  -d '{"id": "66992983-af17-43ad-9fc9-b9a654a42d36", "firstName": "Ada", "lastName": "Lovelace", "email": "ada@example.com"}'

# Create-only: 201, or 409 if the id exists (the existing row is untouched)
curl -XPOST localhost:9000/person -H 'Content-Type: application/json' \
  -d '{"id": "66992983-af17-43ad-9fc9-b9a654a42d36", "firstName": "Someone", "lastName": "Else"}'

# Create a row that deletes itself after 60 seconds (ttlSeconds: 0 = never, at most 20 years)
curl -XPOST 'localhost:9000/person?ttlSeconds=60' -H 'Content-Type: application/json' \
  -d '{"id": "7d0d3c43-5f0b-4c0e-9d0e-2f0b8f6d1a10", "firstName": "Temp", "lastName": "Orary"}'

curl localhost:9000/person/66992983-af17-43ad-9fc9-b9a654a42d36
curl -XDELETE localhost:9000/person/66992983-af17-43ad-9fc9-b9a654a42d36
```

### Many at once: pages, search, batch

`/person/all` and `/person/search` return `{"items": [...], "nextPageToken": "..."}`. `limit` is 1–1000 (default
100). Pass `nextPageToken` back as `pageToken` for the next page; it is `null` on the last one.

```shell
curl 'localhost:9000/person/all?limit=50'
curl 'localhost:9000/person/all?limit=50&pageToken=<nextPageToken>'

# Served by an SAI index: case-insensitive, so lovelace finds Lovelace
curl 'localhost:9000/person/search?lastName=lovelace'

# Parallel lookups; the response lists ids that don't exist separately: {"items": [...], "missing": [...]}
curl 'localhost:9000/person?ids=66992983-af17-43ad-9fc9-b9a654a42d36,1b4e28ba-2fa1-11d2-883f-0016d3cca427'
```

### Bulk: export and import

Both exports stream one JSON object per line ([NDJSON](https://github.com/ndjson/ndjson-spec)), so memory stays
flat however large the table is. The import accepts the same format.

```shell
curl -sN localhost:9000/person/export > persons.ndjson                         # paged; pageSize 1–5000 (default 500)
curl -sN 'localhost:9000/person/export/reactive?window=500' > persons.ndjson   # backpressured; window 1–5000 (default 256)

curl -XPOST localhost:9000/person/import -H 'Content-Type: application/x-ndjson' \
  --data-binary @examples/persons.ndjson                                       # → {"imported": 6}
```

The import takes up to 10,000 lines and validates all of them before writing any. A bad line gives `400` with
`Line N: …`, and nothing is written. Rows are upserted, so you can safely re-run an import. `?ttlSeconds=N` makes
every imported row expire after N seconds. Don't use it to clean up bulk throwaway data in a table you scan: an
expired row becomes a tombstone that stays until `gc_grace_seconds` (10 days by default) has passed and a compaction
runs, and a full-table read that meets more than 100,000 tombstones fails. Deletes leave tombstones too; for load
tests, use the [demo app](#compose) and `TRUNCATE`.

### Count

```shell
curl localhost:9000/person/count              # {"count": 42, "asOf": "..."}: from the background refresh
curl 'localhost:9000/person/count?fresh=true' # counts now (a full table scan)
```

### Errors

Errors are JSON `{"code": <status>, "message": "..."}`, except body validation errors (`422`), which are
`{"errors": ["..."]}`.

| Status | When |
|---|---|
| `400` | malformed JSON; `limit`, `pageSize`, `window` or `ttlSeconds` out of range; missing `lastName` or `ids`; a bad import line (`Line N: …`); a `pageToken` this service didn't issue |
| `404` | unknown person, or an `id` that isn't a UUID |
| `409` | `POST /person` with an id that already exists |
| `422` | a body that fails validation (missing `id`, invalid `email`) |
| `503` + `Retry-After` | Cassandra unreachable, overloaded or short of replicas; the driver's throttler queue is full; or the request ran past its deadline (3s) |
| `500` | anything else; logged with an error id that is also in the response |

## How it works

### A request, end to end

Resources return `CompletionStage`s from the async driver, so no thread waits while Cassandra works.
[`AsyncCompletion`](src/main/java/com/knoma/web/async/AsyncCompletion.java) wraps each one:

- **A deadline.** The driver's timeout covers one query; the deadline (`requestDeadline`, 3s) covers the whole
  request, including requests that run several queries.
- **A thread hop.** The driver completes futures on its Netty I/O threads. Writing the response there would stall
  every other Cassandra request, so the response is finished on a virtual thread instead.

```mermaid
sequenceDiagram
    participant C as Client
    participant J as Jetty
    participant R as PersonResource
    participant D as Driver I/O thread
    participant V as Virtual thread
    C->>J: GET /person/{id}
    J->>R: findById(id)
    R->>D: async query
    Note over J,R: request suspended, no thread held
    D-->>R: row
    R->>V: hop off the I/O thread
    V-->>C: 200 + JSON
    Note over R,V: no answer within 3s → 503 with Retry-After
```

### Bulk import with `Gatherers.mapConcurrent`

```mermaid
flowchart LR
    body["NDJSON body<br/>≤ 10,000 lines"] --> check{"every line<br/>valid?"}
    check -- no --> bad["400 Line N: …<br/>nothing written"]
    check -- yes --> mc["Gatherers.mapConcurrent(16)"]
    t1["virtual thread<br/>save().join()"]
    t2["virtual thread<br/>save().join()"]
    t3["… at most 16<br/>at a time"]
    cass[(Cassandra)]
    mc --> t1 & t2 & t3
    t1 & t2 & t3 --> cass
    mc --> ok["200 {imported: n}"]
```

Each write is plain blocking code (`dao.save(p).toCompletableFuture().join()`) on its own virtual thread, and at
most 16 run at once. A blocked virtual thread holds no OS thread, so this is cheap. 16 is a cap on writes in flight
per import, not a thread pool; the driver's throttler caps the whole app on top of that.
[`PersonImportConcurrencyTest`](src/test/java/com/knoma/web/resource/PersonImportConcurrencyTest.java) checks it:
64 writes of 20ms each, never more than 16 in flight, all on virtual threads, done in well under the 1.28s they
would take one at a time.

### Reactive export with backpressure

`/person/export/reactive` subscribes to the driver's `MappedReactiveResultSet` (a Reactive Streams `Publisher`).
[`BlockingSubscriber`](src/main/java/com/knoma/web/async/BlockingSubscriber.java) never has more than `window` rows
requested, so the app holds at most one window plus the driver's current page (5000 rows) in memory, however large
the table. A slow client slows down the reads from Cassandra once the TCP buffers between it and the app are full.
Those buffers grow to several MB, so a small export (20,000 rows is about 2.5 MB) is read from Cassandra in under a
second even when the client takes much longer to download it.

```mermaid
sequenceDiagram
    participant C as Client
    participant W as Response writer
    participant S as BlockingSubscriber
    participant P as Driver publisher
    S->>P: request(window)
    P-->>S: rows, at most window buffered
    loop every row
        W->>S: next()
        S->>P: request(1)
        W->>C: one NDJSON line
    end
    Note over W,C: flushed every window rows
```

The paged `/person/export` reaches the same result with plain blocking code: it fetches one page at a time on the
request's virtual thread.

Both exports count the rows they read from Cassandra and write in the `person-export.rows` meter (admin
`/metrics`). Three ways to see the backpressure:

- [`examples/backpressure.sh`](examples/backpressure.sh) loads 100,000 rows into the demo app (its own keyspace,
  `cass_drop_demo`), downloads the reactive export with a rate-limited curl, then empties the demo table with
  `TRUNCATE`. Every second it prints the client's row count next to the server's: the server stays a roughly
  constant distance ahead (the TCP buffers) instead of racing to the end.
  ```shell
  docker compose --profile demo up -d           # starts the demo app on 9100/9101
  ./examples/backpressure.sh                    # load, watch, clean; ROWS and RATE (curl --limit-rate) to change it
  ```
  ```
   time     client rows     server rows        ahead
      1s            4683           19605        14922
      5s           24812           47872        23060
     10s           50429           76800        26371
     14s           69643           98816        29173
     15s           75133          100002        24869
     21s          100002          100002            0
  ```
- [`examples/ReactiveClient.java`](examples/ReactiveClient.java) is reactive on both ends: it reads the same export
  with the JDK's own Reactive Streams interfaces (`java.util.concurrent.Flow`), asking for a fixed number of lines
  every 100ms, and prints the same comparison:
  ```shell
  ./examples/backpressure.sh load
  java examples/ReactiveClient.java 5000        # rows per second, against the demo app
  ./examples/backpressure.sh clean
  ```
- [`BlockingSubscriberTest`](src/test/java/com/knoma/web/async/BlockingSubscriberTest.java) checks the bound itself:
  never more than `window` rows requested ahead of the writer.

### Background count

Counting a Cassandra table means a full scan, so
[`PersonCountMonitor`](src/main/java/com/knoma/web/count/PersonCountMonitor.java) recounts every 30s on a managed,
instrumented scheduler, and `/person/count` serves the latest result. A failed refresh keeps the previous count, and
`asOf` shows how old it is. The scan runs under the driver's `full-scan` execution profile (10s timeout, no
scan warning in the logs).

## JDK 25 features

| Feature | Where | Effect |
|---|---|---|
| `Gatherers.mapConcurrent` (JDK 24+) | [`PersonImportResource`](src/main/java/com/knoma/web/resource/PersonImportResource.java) | bounded parallel writes with plain blocking code, no semaphore or future plumbing |
| Virtual threads | `server.enableVirtualThreads` in `config.yml`; the response executor | blocking code (exports, import) costs no OS thread |
| Compact object headers (JEP 519) | `-XX:+UseCompactObjectHeaders` in the image, `./gradlew run` and the tests | 12 → 8 byte object headers: a `Person` in memory takes 212 instead of 245 bytes (−13%) |
| AOT cache (JEPs 483, 514, 515) | the [Dockerfile](Dockerfile) | startup up to the first Cassandra connection: about 1.2s → 0.7s |
| Records, pattern-matching `switch` with `_` | [`Person`](src/main/java/com/knoma/web/pojo/Person.java), [`CassandraExceptionMapper`](src/main/java/com/knoma/web/errors/CassandraExceptionMapper.java) | an immutable entity mapped by the driver; exhaustive error mapping |

To measure the compact headers yourself:

```shell
./gradlew shadowJar
java -XX:-UseCompactObjectHeaders -cp build/libs/cassandra-dropwizard-all.jar examples/CompactHeaders.java
java -XX:+UseCompactObjectHeaders -cp build/libs/cassandra-dropwizard-all.jar examples/CompactHeaders.java
```

Every object saves 4 bytes of header. Because objects are padded to 8 bytes, that turns into a full 8 bytes on the
record and the UUID, and 0 or 8 bytes on each string's character array, depending on its length.

## Cassandra and driver features

| Feature | Where | Effect |
|---|---|---|
| Storage-Attached Index (Cassandra 5.0) | `person_last_name_sai` in [`db.cql`](src/main/resources/cql/db.cql); `@Select(customWhereClause = "last_name = :lastName")` | search on a non-key column without `ALLOW FILTERING`; case-insensitive and Unicode-normalized |
| Lightweight transactions + TTL | `@Insert(ifNotExists = true, ttl = ":ttl")` | `POST` returns whether the insert applied → `201` or `409`; rows can expire |
| Request throttler | `advanced.throttler` in [`application.conf`](src/main/resources/application.conf) | at most 256 requests in flight and 10,000 queued; beyond that, a fast `503` instead of a pile-up |
| Speculative executions | `speculativeExecutionPolicy` in [`config.yml`](config.yml) | a read that hasn't been answered in 100ms also goes to the next replica (up to 2 extra); only for idempotent statements |
| Reactive Streams | `MappedReactiveResultSet<Person> findAllReactive()` | backpressured export |
| Execution profiles | `@StatementAttributes(executionProfileName = "full-scan")` | the count gets its own timeout and no scan warning |
| Driver metrics | `metricsEnabled` and the metric lists in `config.yml` | requests, timeouts, pools, throttling, speculative executions in `/metrics` |

The reads are marked `@StatementAttributes(idempotence = true)` and the writes are not, so only the reads are ever
retried speculatively. On a single node there is no other replica, so `speculative-executions` stays 0. Avoid
mixing `POST` (a lightweight transaction) and `PUT` (a plain write) on the same rows when you need the
lightweight-transaction guarantee.

## Docker

### The image

```mermaid
flowchart LR
    src[source] --> build["build stage<br/>temurin:25-jdk<br/>./gradlew shadowJar"]
    build -- app.jar --> rt["runtime stage<br/>temurin:25-jre + curl"]
    rt --> train["AOT training run<br/>writes app.aot"]
    train --> image[["image<br/>non-root, healthcheck"]]
```

- **Multi-stage**: the jar is built inside Docker, so `docker compose up --build` needs nothing installed on the
  host but Docker. The tests need Cassandra, so they run in CI, not in the image build.
- **AOT cache**: during the build, a training run starts the app, which stops at the first Cassandra connection
  (there is none), and the JVM writes what it loaded and linked to `app.aot`. Every container start maps that file
  instead of redoing the work: startup up to that point drops from about 1.2s to 0.7s, at the cost of about 67 MB
  of image. The cache only applies if the JVM matches the training run, so compact headers and the cache are set in
  `ENTRYPOINT`, where overriding `JDK_JAVA_OPTIONS` can't change them. With a heap over 32 GB the JVM can't use the
  cache; it logs a warning and starts normally.
- **Heap**: `-XX:MaxRAMPercentage=50` sizes the heap from the container's memory limit (compose sets 768m). Not the
  usual 75%: about 240 MB of this app's memory is outside the heap (AOT cache, code cache, metaspace, thread stacks,
  Netty buffers). Under bulk imports the heap fills up, and the container peaked at 605 MB with a 371 MB heap; 75%
  of 512m got it OOM-killed. Override `JDK_JAVA_OPTIONS` for other JVM flags.
- **Runs as a non-root user**, with a `HEALTHCHECK` on the admin port.
- **Build time**: the first build downloads the base images, Gradle and every dependency (a couple of minutes).
  After that, a cache mount keeps Gradle's downloads, and only changes to `src/main` or the build files rerun Gradle;
  editing docs, compose files or tests doesn't.

### Compose

```mermaid
flowchart LR
    cass["cassandra<br/>cassandra:5.0"] -- healthy --> init["cassandra-init<br/>cqlsh -f db.cql<br/>checks the SAI index"]
    init -- "exited 0" --> app["app :9000/9001<br/>keyspace cass_drop"]
    init -- "exited 0" --> demo["app-demo :9100/9101<br/>keyspace cass_drop_demo<br/>(--profile demo)"]
```

`cassandra-init` applies [`db.cql`](src/main/resources/cql/db.cql), which is the only copy of the schema, to two
keyspaces: `cass_drop` for the app and `cass_drop_demo` for the demo app. Then it checks that the SAI index exists in
both and fails if it doesn't: `cqlsh` carries on after a failed statement, so its exit code alone would hide that.
The app prepares its queries at startup and won't start without the index.

The demo app is the same image on its own keyspace, started only with `--profile demo`. Load tests and examples
like `backpressure.sh` run against it, so their data, and its cleanup, never touch the main table.

```shell
docker compose up -d --build                                               # plain-text logs
docker compose --profile demo up -d --build                                # also the demo app
docker compose -f docker-compose.yml -f docker-compose.json-logs.yml up -d # JSON logs, for log shippers
docker compose logs -f app
docker compose --profile demo down                                         # add -v to also drop the data
```

## Operations

All on the admin port, 9001. It listens on 127.0.0.1 unless `ADMIN_BIND_HOST` is set (compose sets `0.0.0.0`).

| Endpoint | What |
|---|---|
| `GET /healthcheck` | `s0` (Cassandra session) and `deadlocks` |
| `GET /metrics` | everything below, as JSON |
| `POST /tasks/refresh-person-count` | recount now |

Metrics worth knowing:

| Metric | What |
|---|---|
| `persons.count` | the background count |
| `person-export.rows` | rows the exports have read from Cassandra and written |
| `person-responses.*`, `person-count-refresh.*` | the app's executors |
| `s0.cql-requests`, `s0.cql-client-timeouts` | driver request latency and timeouts |
| `s0.throttling.delay`, `.queue-size`, `.errors` | the request throttler |
| `s0.nodes.<host:port>.pool.*`, `.errors.request.*`, `.speculative-executions` | per Cassandra node |

```shell
curl -s localhost:9001/metrics | jq '.gauges["persons.count"]'
curl -XPOST localhost:9001/tasks/refresh-person-count
```

## Development

Requires Java 25. Docker is needed for the tests, unless you point them at a Cassandra you already run.

```shell
./gradlew clean build   # compile, test, coverage report, 90% line-coverage gate
```

By default, the tests start a throwaway `cassandra:5.0` with Testcontainers and load `db.cql`. To use a running
Cassandra 5.0+ with the schema applied instead (`cqlsh -f src/main/resources/cql/db.cql`; every statement is
`IF NOT EXISTS`):

```shell
CASSANDRA_HOST=localhost CASSANDRA_PORT=9041 ./gradlew clean build
```

The coverage report is in `build/reports/jacoco/test/html`. CI ([`build.yml`](.github/workflows/build.yml)) runs the
build and, separately, `docker build`.

Run the app on the host, for example against the compose Cassandra:

```shell
./gradlew shadowJar
CASSANDRA_PORT=9041 java -XX:+UseCompactObjectHeaders -jar build/libs/cassandra-dropwizard-all.jar server config.yml
```

### Configuration

[`config.yml`](config.yml) reads these environment variables:

| Variable | Default | What |
|---|---|---|
| `CASSANDRA_HOST` | `localhost` | contact point |
| `CASSANDRA_PORT` | `9042` | CQL port |
| `CASSANDRA_DC` | `datacenter1` | local datacenter for load balancing |
| `ADMIN_BIND_HOST` | `127.0.0.1` | admin connector address |
| `CASSANDRA_KEYSPACE` | `cass_drop` | keyspace of the person table |
| `REQUEST_DEADLINE` | `3s` | time budget per request |

Any other setting can be overridden with a system property, `-Ddw.<path>=<value>` (for example
`-Ddw.personCountRefresh=10s`). Driver settings that `config.yml` can't express live in
[`application.conf`](src/main/resources/application.conf).

### Project layout

```
src/main/java/com/knoma/web/
  WebApp.java, MainModule.java   application and Guice wiring
  resource/                      REST endpoints
  dao/                           driver mapper interfaces
  async/                         AsyncCompletion, BlockingSubscriber
  count/                         background count, admin task
  errors/                        exception → HTTP status mappers
  pojo/                          Person, PersonPage, PersonBatch
src/main/resources/
  cql/db.cql                     schema: keyspace, table, SAI index
  application.conf               driver settings (throttler, execution profiles)
examples/
  demo.sh                        calls every endpoint
  backpressure.sh                makes the reactive export's backpressure visible
  ReactiveClient.java            a Flow-based (Reactive Streams) client for the export
  persons.ndjson                 sample import data
  CompactHeaders.java            compact object header measurement
```
