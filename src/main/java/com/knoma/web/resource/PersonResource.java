package com.knoma.web.resource;

import com.codahale.metrics.annotation.Timed;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.datastax.oss.driver.api.core.cql.BoundStatementBuilder;
import com.datastax.oss.driver.api.core.servererrors.ProtocolError;
import com.google.inject.Inject;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.pojo.Person;
import com.knoma.web.pojo.PersonBatch;
import com.knoma.web.pojo.PersonPage;
import io.dropwizard.jersey.errors.ErrorMessage;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.function.Function;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

@Path("/person")
@Produces(MediaType.APPLICATION_JSON)
public class PersonResource {

    static final int MAX_PAGE_SIZE = 1000;
    static final int MAX_BATCH_IDS = 100;
    /** Cassandra's maximum TTL: 20 years. */
    static final int MAX_TTL_SECONDS = 630_720_000;

    private final PersonDAO dao;
    private final AsyncCompletion async;

    @Inject
    public PersonResource(PersonDAO dao, AsyncCompletion async) {
        this.dao = dao;
        this.async = async;
    }

    @GET
    @Timed
    @Path("/{id}")
    public CompletionStage<Response> getPerson(@PathParam("id") UUID id) {
        return async.complete(dao.findById(id)).thenApply(person -> person != null
                ? Response.ok(person).build()
                : Response.status(Response.Status.NOT_FOUND)
                        .entity(new ErrorMessage(404, "Person " + id + " not found"))
                        .build());
    }

    /**
     * Looks up many persons at once: one async single-partition read per id, all in flight together, combined with
     * {@code allOf}. This is the Cassandra-friendly alternative to {@code WHERE id IN (...)}, which makes one
     * coordinator fan out to every replica and wait for the slowest. The id limit bounds the requests in flight.
     */
    @GET
    @Timed
    public CompletionStage<PersonBatch> getPersonsById(@QueryParam("ids") String ids) {
        List<UUID> wanted = parseIds(ids);
        List<CompletableFuture<Person>> lookups = wanted.stream()
                .map(id -> dao.findById(id).toCompletableFuture())
                .toList();
        return async.complete(CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new)))
                .thenApply(allDone -> {
                    List<Person> found = new ArrayList<>();
                    List<UUID> missing = new ArrayList<>();
                    for (int i = 0; i < wanted.size(); i++) {
                        Person person = lookups.get(i).join(); // already complete
                        if (person != null) {
                            found.add(person);
                        } else {
                            missing.add(wanted.get(i));
                        }
                    }
                    return new PersonBatch(found, missing);
                });
    }

    @DELETE
    @Timed
    @Path("/{id}")
    public CompletionStage<Response> removePerson(@PathParam("id") UUID id) {
        return async.complete(dao.deleteById(id)).thenApply(v -> Response.noContent().build());
    }

    @GET
    @Timed
    @Path("/all")
    public CompletionStage<PersonPage> getPersons(
            @QueryParam("limit") @DefaultValue("100") @Min(1) @Max(MAX_PAGE_SIZE) int limit,
            @QueryParam("pageToken") String pageToken) {
        return page(dao::findAll, limit, pageToken);
    }

    /**
     * Persons by last name, served by the SAI index {@code person_last_name_sai} (Cassandra 5.0+, see db.cql).
     * The index is case-insensitive and Unicode-normalized, so {@code lovelace} finds {@code Lovelace}. Paged like
     * {@code /all}.
     */
    @GET
    @Timed
    @Path("/search")
    public CompletionStage<PersonPage> searchByLastName(
            @QueryParam("lastName") String lastName,
            @QueryParam("limit") @DefaultValue("100") @Min(1) @Max(MAX_PAGE_SIZE) int limit,
            @QueryParam("pageToken") String pageToken) {
        if (lastName == null || lastName.isBlank()) {
            throw new BadRequestException("lastName is required, e.g. ?lastName=Lovelace");
        }
        return page(statement -> dao.findByLastName(lastName.strip(), statement), limit, pageToken);
    }

    private CompletionStage<PersonPage> page(
            Function<UnaryOperator<BoundStatementBuilder>, CompletionStage<MappedAsyncPagingIterable<Person>>> query,
            int limit, String pageToken) {
        ByteBuffer pagingState = decodePageToken(pageToken);
        return async.complete(query.apply(statement -> statement.setPageSize(limit).setPagingState(pagingState)))
                .thenApply(PersonResource::toPage)
                .exceptionally(error -> {
                    // Cassandra rejects paging states it didn't issue (e.g. a tampered token) as a protocol error.
                    if (pagingState != null && AsyncCompletion.rootCause(error) instanceof ProtocolError) {
                        throw new BadRequestException("Invalid pageToken");
                    }
                    throw new CompletionException(AsyncCompletion.rootCause(error));
                });
    }

    /**
     * Creates a person only if the id is free: 201 with a Location header, or 409 when the id exists (the existing
     * row is left untouched). {@code ?ttlSeconds=N} makes the row expire after N seconds. Compare {@code PUT}, which
     * is an upsert.
     */
    @POST
    @Timed
    @Consumes(MediaType.APPLICATION_JSON)
    public CompletionStage<Response> createPerson(
            @NotNull @Valid Person person,
            @QueryParam("ttlSeconds") @DefaultValue("0") @Min(0) @Max(MAX_TTL_SECONDS) int ttlSeconds) {
        return async.complete(dao.createIfAbsent(person, ttlSeconds)).thenApply(applied -> applied
                ? Response.created(location(person)).entity(person).build()
                : Response.status(Response.Status.CONFLICT)
                        .entity(new ErrorMessage(409, "Person " + person.id() + " already exists"))
                        .build());
    }

    @PUT
    @Timed
    @Consumes(MediaType.APPLICATION_JSON)
    public CompletionStage<Response> addPerson(@NotNull @Valid Person person) {
        return async.complete(dao.save(person)).thenApply(v -> Response
                .created(location(person))
                .entity(person)
                .build());
    }

    private static URI location(Person person) {
        return UriBuilder.fromResource(PersonResource.class).path("{id}").build(person.id());
    }

    /** Comma-separated UUIDs, de-duplicated in order; 400 when missing, malformed or over the limit. */
    private static List<UUID> parseIds(String ids) {
        if (ids == null || ids.isBlank()) {
            throw new BadRequestException("ids is required, e.g. ?ids=<uuid>,<uuid>");
        }
        Set<UUID> parsed = new LinkedHashSet<>();
        for (String id : ids.split(",")) {
            try {
                parsed.add(UUID.fromString(id.strip()));
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("Invalid id: " + id.strip());
            }
        }
        if (parsed.size() > MAX_BATCH_IDS) {
            throw new BadRequestException("At most " + MAX_BATCH_IDS + " ids per request");
        }
        return List.copyOf(parsed);
    }

    private static PersonPage toPage(MappedAsyncPagingIterable<Person> page) {
        List<Person> items = new ArrayList<>();
        page.currentPage().forEach(items::add);
        // Cassandra may report another page that turns out to be empty; clients just get an empty last page.
        String next = page.hasMorePages() ? encodePageToken(page.getExecutionInfo().getPagingState()) : null;
        return new PersonPage(items, next);
    }

    private static String encodePageToken(ByteBuffer pagingState) {
        // The buffer may be a read-only slice, so copy its remaining bytes instead of calling array().
        byte[] bytes = new byte[pagingState.remaining()];
        pagingState.duplicate().get(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ByteBuffer decodePageToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            return ByteBuffer.wrap(Base64.getUrlDecoder().decode(token));
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid pageToken");
        }
    }
}
