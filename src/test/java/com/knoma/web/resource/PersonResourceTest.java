package com.knoma.web.resource;

import com.knoma.web.WebApp;
import com.knoma.web.config.WebConfig;
import com.knoma.web.pojo.Person;
import io.dropwizard.testing.ConfigOverride;
import io.dropwizard.testing.junit5.DropwizardAppExtension;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.cassandra.CassandraContainer;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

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
        CassandraContainer cassandra = new CassandraContainer("cassandra:latest")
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
                    ConfigOverride.config("cassandra.contactPoints[0].host", CASSANDRA.getHostString()),
                    ConfigOverride.config("cassandra.contactPoints[0].port", String.valueOf(CASSANDRA.getPort()))
            );

    @BeforeAll
    public static void setup() {
        RestAssured.baseURI = "http://localhost";
        RestAssured.port = RULE.getLocalPort();
    }

    private Person createTestPerson(UUID id) {
        // Person POJO must have UUID, name, lastName, email fields/constructor
        Person person = new Person(id, "TestName", "TestLast", "test." + id.toString().substring(0, 8) + "@example.com");

        return given()
                .contentType(ContentType.JSON)
                .body(person)
                .when()
                .put("/person")
                .then()
                .log().ifValidationFails()
                .statusCode(201)
                .body("id", equalTo(id.toString()))
                .body("firstName", equalTo(person.getFirstName()))
                .extract().body().as(Person.class);
    }

    @Test
    public void createPersonSuccess() {
        UUID id = UUID.randomUUID();
        createTestPerson(id);
    }

    @Test
    public void getPersonSuccess() {
        UUID id = UUID.randomUUID();
        Person createdPerson = createTestPerson(id);

        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/{id}", createdPerson.getId())
                .then()
                .log().ifValidationFails()
                .statusCode(200)
                .body("id", equalTo(createdPerson.getId().toString()))
                .body("firstName", equalTo(createdPerson.getFirstName()))
                .body("lastName", equalTo(createdPerson.getLastName()))
                .body("email", equalTo(createdPerson.getEmail()))
                .statusCode(200);
    }

    @Test
    public void getPersonNotFound() {
        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/{id}", UUID.randomUUID())
                .then()
                .log().ifValidationFails()
                .statusCode(200)
                .body("id", is(nullValue()));
    }

    @Test
    public void getAllPersonSuccess() {
        createTestPerson(UUID.randomUUID());

        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/all")
                .then()
                .log().ifValidationFails()
                .statusCode(200)
                .body("size()", greaterThan(0));
    }

    @Test
    public void getPersonCountSuccess() {
        createTestPerson(UUID.randomUUID());

        given()
                .accept(ContentType.JSON)
                .when()
                .get("/person/count")
                .then()
                .log().ifValidationFails()
                .statusCode(200)
                .body("count", greaterThan(0));
    }
}