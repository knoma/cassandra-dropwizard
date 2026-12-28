package com.knoma.web.resource;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.google.inject.Inject;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.pojo.Person;
import io.dropwizard.jersey.validation.Validators;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Gatherers;

/**
 * Bulk import from NDJSON (one person per line, the format {@code GET /person/export} produces).
 * <ul>
 *   <li>Every line is parsed and validated first, so a bad line is a 400 and nothing is written.</li>
 *   <li>Then the writes run with {@link Gatherers#mapConcurrent}: each write is plain blocking code
 *   ({@code save(...).join()}) on its own virtual thread, with at most {@value #CONCURRENCY} in flight. That is the
 *   JDK 24+ way to bound concurrency without a semaphore or a hand-built CompletableFuture pipeline. Compare
 *   {@code GET /person?ids=...}, which solves "many requests at once" with {@code CompletableFuture.allOf}.</li>
 *   <li>Writes are upserts, so re-running an import is safe. If Cassandra fails part-way, the writes already done
 *   stay done (503); re-run the import.</li>
 *   <li>{@code ?ttlSeconds=N} makes every imported row expire after N seconds, which suits demo and test data.</li>
 * </ul>
 * This method is synchronous: it runs on Jetty's request thread, which is a virtual thread
 * ({@code server.enableVirtualThreads}), so blocking here is cheap.
 */
@Path("/person/import")
public class PersonImportResource {

    static final int CONCURRENCY = 16;
    static final int MAX_LINES = 10_000;

    private final PersonDAO dao;
    private final ObjectReader reader;
    private final Validator validator = Validators.newValidator();

    @Inject
    public PersonImportResource(PersonDAO dao, ObjectMapper mapper) {
        this.dao = dao;
        this.reader = mapper.readerFor(Person.class);
    }

    @POST
    @Timed
    @Consumes(PersonExportResource.NDJSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Integer> importPersons(
            InputStream body, @QueryParam("ttlSeconds") @DefaultValue("0") int ttlSeconds) throws IOException {
        if (ttlSeconds < 0 || ttlSeconds > PersonResource.MAX_TTL_SECONDS) {
            throw new BadRequestException("ttlSeconds must be between 0 and " + PersonResource.MAX_TTL_SECONDS);
        }
        List<Person> persons = parseAndValidate(body);
        long imported = persons.stream()
                .gather(Gatherers.mapConcurrent(CONCURRENCY, person -> {
                    // blocking is fine on a virtual thread
                    dao.saveWithTtl(person, ttlSeconds).toCompletableFuture().join();
                    return person.id();
                }))
                .count();
        return Map.of("imported", Math.toIntExact(imported));
    }

    private List<Person> parseAndValidate(InputStream body) throws IOException {
        List<Person> persons = new ArrayList<>();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            int lineNumber = 0;
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                if (persons.size() == MAX_LINES) {
                    throw new BadRequestException("At most " + MAX_LINES + " persons per import");
                }
                persons.add(parse(line, lineNumber));
            }
        }
        if (persons.isEmpty()) {
            throw new BadRequestException("No persons in the request body (expected one JSON object per line)");
        }
        return persons;
    }

    private Person parse(String line, int lineNumber) {
        Person person;
        try {
            person = reader.readValue(line);
        } catch (JsonProcessingException e) {
            throw new BadRequestException("Line " + lineNumber + ": not a valid person JSON object");
        }
        Set<ConstraintViolation<Person>> violations = validator.validate(person);
        if (!violations.isEmpty()) {
            ConstraintViolation<Person> first = violations.iterator().next();
            throw new BadRequestException("Line " + lineNumber + ": " + first.getPropertyPath() + " " + first.getMessage());
        }
        return person;
    }
}
