package com.knoma.web.resource;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverExecutionProfile;
import com.knoma.web.WebApp;
import com.knoma.web.config.WebConfig;
import com.knoma.web.pojo.Person;
import io.dropwizard.testing.ConfigOverride;
import io.dropwizard.testing.junit5.DropwizardAppExtension;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.cassandra.CassandraContainer;
import ru.vyarus.dropwizard.guice.injector.lookup.InjectorLookup;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * End-to-end tests against a real Cassandra. Tests never truncate the table (an external Cassandra may hold
 * dev data), so they only assert on rows they create themselves and on before/after count differences, and they
 * delete every row they create.
 */
@ExtendWith(DropwizardExtensionsSupport.class)
public class PersonResourceTest {

    /**
     * Uses an already-running Cassandra when CASSANDRA_HOST is set (e.g. started via docker compose,
     * schema created by cassandra-init); otherwise starts a throwaway one with Testcontainers.
     */
    private static final InetSocketAddress CASSANDRA = cassandraContactPoint();

    @SuppressWarnings("resource")
    private static InetSocketAddress cassandraContactPoint() {
        String host = System.getenv("CASSANDRA_HOST");
        if (host != null && !host.isBlank()) {
            String port = System.getenv().getOrDefault("CASSANDRA_PORT", "9042");
            return InetSocketAddress.createUnresolved(host, Integer.parseInt(port));
        }
        CassandraContainer cassandra = new CassandraContainer("cassandra:5.0")
                .withStartupTimeout(Duration.ofMinutes(2))
                .withInitScript("cql/db.cql");
        cassandra.start();
        return cassandra.getContactPoint();
    }

    public static final DropwizardAppExtension<WebConfig> RULE =
            new DropwizardAppExtension<>(
                    WebApp.class,
                    "config.yml",
                    ConfigOverride.config("server.applicationConnectors[0].port", "0"),
                    ConfigOverride.config("server.adminConnectors[0].port", "0"),
                    ConfigOverride.config("cassandra.contactPoints[0].host", CASSANDRA.getHostString()),
                    ConfigOverride.config("cassandra.contactPoints[0].port", String.valueOf(CASSANDRA.getPort()))
            );

    @BeforeAll
    public static void setup() {
        RestAssured.baseURI = "http://localhost";
        RestAssured.port = RULE.getLocalPort();
    }

    private static Person newPerson(UUID id) {
        return new Person(id, "TestName", "TestLast", "test." + id.toString().substring(0, 8) + "@example.com");
    }

    /** Ids of rows this test created; JUnit makes a new instance per test, so this is per test. */
    private final List<UUID> createdIds = new ArrayList<>();

    @AfterEach
    public void deleteCreatedPersons() {
        createdIds.forEach(id -> given().when().delete("/person/{id}", id).then().statusCode(204));
    }

    private Person createTestPerson() {
        UUID id = UUID.randomUUID();
        createdIds.add(id); // before the PUT, so a half-finished create is still cleaned up
        Person person = newPerson(id);

        return given()
                .contentType(ContentType.JSON)
                .body(person)
                .when()
                .put("/person")
                .then()
                .log().ifValidationFails()
                .statusCode(201)
                .header("Location", endsWith("/person/" + id))
                .body("id", equalTo(id.toString()))
                .body("firstName", equalTo(person.firstName()))
                .extract().body().as(Person.class);
    }

    private static long count() {
        return given().accept(ContentType.JSON).queryParam("fresh", true)
                .when().get("/person/count")
                .then().statusCode(200)
                .extract().jsonPath().getLong("count");
    }

    @Test
    public void createPersonSuccess() {
        createTestPerson();
    }

    @Test
    public void createPersonIsAnUpsert() {
        Person created = createTestPerson();
        Person renamed = new Person(created.id(), "Renamed", created.lastName(), created.email());

        given().contentType(ContentType.JSON).body(renamed)
                .when().put("/person")
                .then().log().ifValidationFails().statusCode(201);

        given().accept(ContentType.JSON)
                .when().get("/person/{id}", created.id())
                .then().log().ifValidationFails()
                .statusCode(200)
                .body("firstName", equalTo("Renamed"));
    }

    @Test
    public void postCreatesOnlyWhenTheIdIsFree() {
        UUID id = UUID.randomUUID();
        createdIds.add(id);
        Person original = newPerson(id);

        given().contentType(ContentType.JSON).body(original)
                .when().post("/person")
                .then().log().ifValidationFails()
                .statusCode(201)
                .header("Location", endsWith("/person/" + id));

        // Same id again: 409, and the existing row is untouched (unlike PUT, which overwrites).
        given().contentType(ContentType.JSON).body(new Person(id, "Other", "Name", "other@example.com"))
                .when().post("/person")
                .then().log().ifValidationFails()
                .statusCode(409)
                .body("message", containsString("already exists"));

        given().when().get("/person/{id}", id)
                .then().statusCode(200).body("firstName", equalTo(original.firstName()));
    }

    @Test
    public void postWithTtlCreatesAPersonThatExpires() throws InterruptedException {
        UUID id = UUID.randomUUID();
        createdIds.add(id);

        given().contentType(ContentType.JSON).body(newPerson(id)).queryParam("ttlSeconds", 2)
                .when().post("/person")
                .then().log().ifValidationFails().statusCode(201);
        given().when().get("/person/{id}", id).then().statusCode(200);

        Thread.sleep(3_000);
        given().when().get("/person/{id}", id).then().statusCode(404);
    }

    @Test
    public void postRejectsOutOfRangeTtl() {
        given().contentType(ContentType.JSON).body(newPerson(UUID.randomUUID())).queryParam("ttlSeconds", -1)
                .when().post("/person")
                .then().log().ifValidationFails().statusCode(400);
    }

    @Test
    public void createPersonWithoutIdIsRejected() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"firstName\":\"NoId\",\"lastName\":\"Person\",\"email\":\"no.id@example.com\"}")
                .when()
                .put("/person")
                .then()
                .log().ifValidationFails()
                .statusCode(422)
                .body("errors", hasItem(containsString("id")));
    }

    @Test
    public void createPersonWithInvalidEmailIsRejected() {
        given()
                .contentType(ContentType.JSON)
                .body(new Person(UUID.randomUUID(), "Bad", "Email", "not-an-email"))
                .when()
                .put("/person")
                .then()
                .log().ifValidationFails()
                .statusCode(422)
                .body("errors", hasItem(containsString("email")));
    }

    @Test
    public void createPersonWithoutBodyIsRejected() {
        given()
                .contentType(ContentType.JSON)
                .when()
                .put("/person")
                .then()
                .log().ifValidationFails()
                .statusCode(422);
    }

    @Test
    public void createPersonWithMalformedJsonIsRejected() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"id\": ")
                .when()
                .put("/person")
                .then()
                .log().ifValidationFails()
                .statusCode(400);
    }

    @Test
    public void getPersonSuccess() {
        Person createdPerson = createTestPerson();

        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/{id}", createdPerson.id())
                .then()
                .log().ifValidationFails()
                .statusCode(200)
                .body("id", equalTo(createdPerson.id().toString()))
                .body("firstName", equalTo(createdPerson.firstName()))
                .body("lastName", equalTo(createdPerson.lastName()))
                .body("email", equalTo(createdPerson.email()));
    }

    @Test
    public void getPersonNotFound() {
        UUID id = UUID.randomUUID();
        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/{id}", id)
                .then()
                .log().ifValidationFails()
                .statusCode(404)
                .body("code", equalTo(404))
                .body("message", containsString(id.toString()));
    }

    @Test
    public void getPersonWithInvalidIdIsNotFound() {
        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/{id}", "not-a-uuid")
                .then()
                .log().ifValidationFails()
                .statusCode(404);
    }

    @Test
    public void deletePersonSuccess() {
        Person createdPerson = createTestPerson();

        given().when().delete("/person/{id}", createdPerson.id())
                .then().log().ifValidationFails().statusCode(204);

        given().accept(ContentType.JSON)
                .when().get("/person/{id}", createdPerson.id())
                .then().log().ifValidationFails().statusCode(404);

        // Deleting is idempotent.
        given().when().delete("/person/{id}", createdPerson.id())
                .then().log().ifValidationFails().statusCode(204);
    }

    @Test
    public void deletePersonWithInvalidIdIsNotFound() {
        given().when().delete("/person/{id}", "not-a-uuid")
                .then().log().ifValidationFails().statusCode(404);
    }

    @Test
    public void countTracksCreateAndDelete() {
        long before = count();
        Person createdPerson = createTestPerson();
        assertThat(count(), is(before + 1));

        given().when().delete("/person/{id}", createdPerson.id()).then().statusCode(204);
        assertThat(count(), is(before));
    }

    @Test
    public void getAllPagesThroughEveryPerson() {
        Set<String> created = new HashSet<>();
        IntStream.range(0, 5).forEach(i -> created.add(createTestPerson().id().toString()));

        int pageSize = 2;
        Set<String> seen = new HashSet<>();
        String pageToken = null;
        int pages = 0;
        do {
            var request = given().accept(ContentType.JSON).queryParam("limit", pageSize);
            if (pageToken != null) {
                request.queryParam("pageToken", pageToken);
            }
            JsonPath page = request.when().get("/person/all")
                    .then().log().ifValidationFails().statusCode(200)
                    .extract().jsonPath();
            List<String> ids = page.getList("items.id", String.class);
            assertThat(ids.size(), lessThanOrEqualTo(pageSize));
            seen.addAll(ids);
            pageToken = page.getString("nextPageToken");
            assertThat("paging did not terminate", ++pages, lessThan(100_000));
        } while (pageToken != null);

        assertThat(seen, hasItems(created.toArray(String[]::new)));
        assertThat(pages, greaterThanOrEqualTo(3));
    }

    @Test
    public void batchLookupReturnsFoundPersonsInOrderAndMissingIds() {
        Person first = createTestPerson();
        Person second = createTestPerson();
        UUID unknown = UUID.randomUUID();

        given().accept(ContentType.JSON)
                .queryParam("ids", second.id() + "," + unknown + ", " + first.id() + "," + second.id())
                .when().get("/person")
                .then().log().ifValidationFails()
                .statusCode(200)
                .body("items.id", contains(second.id().toString(), first.id().toString()))
                .body("missing", contains(unknown.toString()));
    }

    @Test
    public void batchLookupRejectsBadIds() {
        given().when().get("/person")
                .then().log().ifValidationFails().statusCode(400).body("message", containsString("ids is required"));

        given().queryParam("ids", UUID.randomUUID() + ",not-a-uuid")
                .when().get("/person")
                .then().log().ifValidationFails().statusCode(400).body("message", is("Invalid id: not-a-uuid"));

        String tooMany = String.join(",", IntStream.range(0, PersonResource.MAX_BATCH_IDS + 1)
                .mapToObj(i -> UUID.randomUUID().toString()).toList());
        given().queryParam("ids", tooMany)
                .when().get("/person")
                .then().log().ifValidationFails().statusCode(400).body("message", containsString("At most"));
    }

    @Test
    public void exportStreamsEveryPersonAsNdjson() {
        Set<String> created = new HashSet<>();
        IntStream.range(0, 5).forEach(i -> created.add(createTestPerson().id().toString()));
        long expectedRows = count();

        // pageSize=2 makes the export stream several Cassandra pages.
        var response = given().queryParam("pageSize", 2)
                .when().get("/person/export")
                .then().log().ifValidationFails()
                .statusCode(200)
                .contentType(PersonExportResource.NDJSON)
                .extract();

        List<String> lines = response.body().asString().lines().toList();
        Set<String> ids = new HashSet<>();
        for (String line : lines) {
            ids.add(JsonPath.from(line).getString("id")); // every line is a complete JSON object
        }
        assertThat((long) lines.size(), is(expectedRows));
        assertThat(ids.size(), is(lines.size()));
        assertThat(ids, hasItems(created.toArray(String[]::new)));
    }

    @Test
    public void reactiveExportStreamsTheSameRows() {
        Set<String> created = new HashSet<>();
        IntStream.range(0, 5).forEach(i -> created.add(createTestPerson().id().toString()));
        long expectedRows = count();

        // window=2: at most two rows requested ahead of the writer.
        List<String> lines = given().queryParam("window", 2)
                .when().get("/person/export/reactive")
                .then().log().ifValidationFails()
                .statusCode(200)
                .contentType(PersonExportResource.NDJSON)
                .extract().body().asString().lines().toList();

        Set<String> ids = new HashSet<>();
        lines.forEach(line -> ids.add(JsonPath.from(line).getString("id")));
        assertThat((long) lines.size(), is(expectedRows));
        assertThat(ids.size(), is(lines.size()));
        assertThat(ids, hasItems(created.toArray(String[]::new)));
    }

    @Test
    public void searchFindsPersonsByLastNameIgnoringCase() {
        // A last name no other test row has, so the result is exactly these persons.
        String lastName = "Sai" + UUID.randomUUID().toString().replace("-", "");
        List<UUID> ids = IntStream.range(0, 3).mapToObj(i -> {
            UUID id = UUID.randomUUID();
            createdIds.add(id);
            given().contentType(ContentType.JSON)
                    .body(new Person(id, "First" + i, lastName, "sai" + i + "@example.com"))
                    .when().put("/person").then().statusCode(201);
            return id;
        }).toList();

        // Two per page, searched in lower case: the index is case-insensitive.
        String pageToken = given().queryParam("lastName", lastName.toLowerCase()).queryParam("limit", 2)
                .when().get("/person/search")
                .then().log().ifValidationFails()
                .statusCode(200)
                .body("items", hasSize(2))
                .body("items.lastName", everyItem(equalTo(lastName)))
                .body("nextPageToken", notNullValue())
                .extract().path("nextPageToken");

        List<String> secondPage = given().queryParam("lastName", lastName.toUpperCase()).queryParam("limit", 2)
                .queryParam("pageToken", pageToken)
                .when().get("/person/search")
                .then().statusCode(200)
                .extract().path("items.id");
        List<String> firstPage = given().queryParam("lastName", lastName).queryParam("limit", 2)
                .when().get("/person/search")
                .then().statusCode(200)
                .extract().path("items.id");

        List<String> found = new ArrayList<>(firstPage);
        found.addAll(secondPage);
        assertThat(found, containsInAnyOrder(ids.stream().map(UUID::toString).toArray()));
    }

    @Test
    public void searchRequiresALastName() {
        given().when().get("/person/search")
                .then().statusCode(400).body("message", startsWith("lastName is required"));
        given().queryParam("lastName", "  ").when().get("/person/search")
                .then().statusCode(400);
    }

    @Test
    public void importWritesEveryPersonFromNdjson() {
        List<Person> persons = IntStream.range(0, 3).mapToObj(i -> newPerson(UUID.randomUUID())).toList();
        persons.forEach(person -> createdIds.add(person.id()));
        String ndjson = persons.stream()
                .map(p -> "{\"id\":\"" + p.id() + "\",\"firstName\":\"" + p.firstName() + "\",\"lastName\":\""
                        + p.lastName() + "\",\"email\":\"" + p.email() + "\"}")
                .collect(java.util.stream.Collectors.joining("\n"));

        given().contentType(PersonExportResource.NDJSON).body(ndjson.getBytes(StandardCharsets.UTF_8))
                .when().post("/person/import")
                .then().log().ifValidationFails()
                .statusCode(200)
                .body("imported", is(3));

        persons.forEach(p -> given().when().get("/person/{id}", p.id())
                .then().statusCode(200).body("email", equalTo(p.email())));
    }

    @Test
    public void importWithTtlWritesRowsThatExpire() throws InterruptedException {
        UUID id = UUID.randomUUID();
        createdIds.add(id);
        String ndjson = "{\"id\":\"" + id + "\",\"firstName\":\"Expiring\"}\n";

        given().contentType(PersonExportResource.NDJSON).body(ndjson.getBytes(StandardCharsets.UTF_8))
                .queryParam("ttlSeconds", 2)
                .when().post("/person/import")
                .then().log().ifValidationFails()
                .statusCode(200).body("imported", is(1));
        given().when().get("/person/{id}", id).then().statusCode(200);

        Thread.sleep(3_000);
        given().when().get("/person/{id}", id).then().statusCode(404);
    }

    @Test
    public void importRejectsOutOfRangeTtl() {
        given().contentType(PersonExportResource.NDJSON)
                .body("{\"id\":\"%s\"}".formatted(UUID.randomUUID()).getBytes(StandardCharsets.UTF_8))
                .queryParam("ttlSeconds", -1)
                .when().post("/person/import")
                .then().statusCode(400).body("message", startsWith("ttlSeconds must be between"));
    }

    @Test
    public void exportsCountTheRowsTheyWrite() {
        var rows = RULE.getEnvironment().metrics().meter(PersonExportResource.ROWS_METER);
        long before = rows.getCount();

        int paged = given().when().get("/person/export").then().statusCode(200)
                .extract().asString().split("\n", -1).length - 1;
        int reactive = given().when().get("/person/export/reactive").then().statusCode(200)
                .extract().asString().split("\n", -1).length - 1;

        assertThat(rows.getCount() - before, is((long) paged + reactive));
    }

    @Test
    public void importRejectsABadLineAndWritesNothing() {
        UUID first = UUID.randomUUID();
        createdIds.add(first);
        String ndjson = "{\"id\":\"" + first + "\",\"firstName\":\"A\"}\n"
                + "{\"firstName\":\"no id\"}\n";

        given().contentType(PersonExportResource.NDJSON).body(ndjson.getBytes(StandardCharsets.UTF_8))
                .when().post("/person/import")
                .then().log().ifValidationFails()
                .statusCode(400)
                .body("message", startsWith("Line 2: id"));

        given().when().get("/person/{id}", first).then().statusCode(404);

        given().contentType(PersonExportResource.NDJSON).body("\n\n".getBytes(StandardCharsets.UTF_8))
                .when().post("/person/import")
                .then().statusCode(400).body("message", startsWith("No persons"));
    }

    @Test
    public void exportRejectsOutOfRangePageSize() {
        given().queryParam("pageSize", 0)
                .when().get("/person/export")
                .then().log().ifValidationFails()
                .statusCode(400)
                .contentType(ContentType.JSON)
                .body("message", containsString("pageSize"));
    }

    @Test
    public void cachedCountIsTheLastRefresh() {
        createTestPerson();
        JsonPath fresh = given().queryParam("fresh", true).when().get("/person/count")
                .then().statusCode(200).extract().jsonPath();
        JsonPath cached = given().when().get("/person/count")
                .then().statusCode(200).extract().jsonPath();

        assertThat(cached.getLong("count"), is(fresh.getLong("count")));
        assertThat(cached.getString("asOf"), is(fresh.getString("asOf")));
        assertThat(java.time.Instant.parse(cached.getString("asOf")), is(notNullValue()));
    }

    @Test
    public void metricsExposeCountGaugeAndInstrumentedExecutors() {
        long rows = count(); // also refreshes the gauge
        given().when().get("/person/" + createTestPerson().id()).then().statusCode(200);

        JsonPath metrics = given().port(RULE.getAdminPort()).when().get("/metrics")
                .then().log().ifValidationFails().statusCode(200).extract().jsonPath();

        assertThat(metrics.getLong("gauges.'persons.count'.value"), is(rows));
        assertThat(metrics.getLong("meters.'person-responses.completed'.count"), greaterThan(0L));
        assertThat(metrics.getLong("meters.'person-count-refresh.completed'.count"), greaterThan(0L));
    }

    @Test
    public void metricsIncludeCassandraDriverMetrics() {
        createTestPerson();

        JsonPath metrics = given().port(RULE.getAdminPort()).when().get("/metrics")
                .then().statusCode(200).extract().jsonPath();

        assertThat(metrics.getLong("timers.'s0.cql-requests'.count"), greaterThan(0L));
        assertThat(metrics.getInt("gauges.'s0.connected-nodes'.value"), greaterThan(0));
        Map<String, Object> gauges = metrics.getMap("gauges");
        assertThat(gauges.keySet(), hasItem(allOf(startsWith("s0.nodes."), endsWith(".pool.open-connections"))));
    }

    @Test
    public void driverRunsWithThrottlerAndSpeculativeExecutions() {
        CqlSession session = InjectorLookup.getInjector(RULE.getApplication()).orElseThrow()
                .getInstance(CqlSession.class);
        DriverExecutionProfile config = session.getContext().getConfig().getDefaultProfile();

        assertThat(config.getString(DefaultDriverOption.REQUEST_THROTTLER_CLASS), endsWith("ConcurrencyLimitingRequestThrottler"));
        assertThat(config.getInt(DefaultDriverOption.REQUEST_THROTTLER_MAX_CONCURRENT_REQUESTS), is(256));
        assertThat(config.getString(DefaultDriverOption.SPECULATIVE_EXECUTION_POLICY_CLASS), endsWith("ConstantSpeculativeExecutionPolicy"));
        assertThat(config.getInt(DefaultDriverOption.SPECULATIVE_EXECUTION_MAX), is(2));

        JsonPath metrics = given().port(RULE.getAdminPort()).when().get("/metrics")
                .then().statusCode(200).extract().jsonPath();
        assertThat(metrics.getMap("timers").keySet(), hasItem("s0.throttling.delay"));
        assertThat(metrics.getMap("gauges").keySet(), hasItem("s0.throttling.queue-size"));
        assertThat(metrics.getMap("counters").keySet(),
                hasItem(allOf(startsWith("s0.nodes."), endsWith(".speculative-executions"))));
    }

    @Test
    public void refreshTaskRecountsOnTheAdminPort() {
        long rows = count();

        given().port(RULE.getAdminPort())
                .when().post("/tasks/refresh-person-count")
                .then().log().ifValidationFails()
                .statusCode(200)
                .body(startsWith("count=" + rows + " asOf="));
    }

    @Test
    public void getAllRejectsOutOfRangeLimit() {
        given().accept(ContentType.JSON).queryParam("limit", 0)
                .when().get("/person/all")
                .then().log().ifValidationFails().statusCode(400);

        given().accept(ContentType.JSON).queryParam("limit", PersonResource.MAX_PAGE_SIZE + 1)
                .when().get("/person/all")
                .then().log().ifValidationFails().statusCode(400);
    }

    @Test
    public void getAllRejectsMalformedPageToken() {
        given().accept(ContentType.JSON).queryParam("pageToken", "not base64!")
                .when().get("/person/all")
                .then().log().ifValidationFails().statusCode(400);
    }

    @Test
    public void getAllRejectsTamperedPageToken() {
        // Valid base64url, but not a paging state Cassandra issued.
        String tampered = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("not a real paging state".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        given().accept(ContentType.JSON).queryParam("pageToken", tampered)
                .when().get("/person/all")
                .then().log().ifValidationFails().statusCode(400)
                .body("message", equalTo("Invalid pageToken"));
    }

    @Test
    public void healthCheckReportsCassandraHealthy() {
        given()
                .port(RULE.getAdminPort())
                .accept(ContentType.JSON)
                .when()
                .get("/healthcheck")
                .then()
                .log().ifValidationFails()
                .statusCode(200)
                .body("s0.healthy", is(true));
    }
}
