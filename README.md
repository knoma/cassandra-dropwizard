[![Build](https://github.com/knoma/cassandra-dropwizard/actions/workflows/build.yml/badge.svg)](https://github.com/knoma/cassandra-dropwizard/actions/workflows/build.yml)
# REST Webservice using Dropwizard and Cassandra
Simple REST web service using Dropwizard 5 and the Apache Cassandra Java driver 4.19, running on Java 25
virtual threads.

### Requirements
 - Cassandra
 - Java 25
 - Curl
 - Docker

Apply the keyspace and table from the [cql folder](src/main/resources/cql/db.cql).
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

Count persons. This scans the whole table, so avoid it on large tables.
```shell script
curl -v "localhost:9000/person/count"
```

Delete a person. Returns `204`, including when the person doesn't exist.
```shell script
curl -v -XDELETE "localhost:9000/person/66992983-af17-43ad-9fc9-b9a654a42d36"
```

### Errors
Errors are JSON: `{"code": <status>, "message": "..."}`, except validation errors (`422`), which are `{"errors": ["..."]}`.
 - `400`: malformed JSON, out-of-range `limit`, or a `pageToken` that wasn't issued by this service
 - `404`: unknown person, or an `id` that isn't a UUID
 - `422`: a body that fails validation (missing `id`, invalid `email`)
 - `503`: Cassandra is unreachable, overloaded or short of replicas; retry later
 - `500`: anything else (logged with an error ID that is also included in the response)
