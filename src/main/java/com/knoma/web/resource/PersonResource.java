package com.knoma.web.resource;

import com.codahale.metrics.annotation.Timed;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.datastax.oss.driver.api.core.servererrors.ProtocolError;
import com.google.inject.Inject;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.pojo.Person;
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
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

@Path("/person")
@Produces(MediaType.APPLICATION_JSON)
public class PersonResource {

    static final int MAX_PAGE_SIZE = 1000;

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
        ByteBuffer pagingState = decodePageToken(pageToken);
        return async.complete(dao.findAll(statement -> statement.setPageSize(limit).setPagingState(pagingState)))
                .thenApply(PersonResource::toPage)
                .exceptionally(error -> {
                    // Cassandra rejects paging states it didn't issue (e.g. a tampered token) as a protocol error.
                    if (pagingState != null && AsyncCompletion.rootCause(error) instanceof ProtocolError) {
                        throw new BadRequestException("Invalid pageToken");
                    }
                    throw new CompletionException(AsyncCompletion.rootCause(error));
                });
    }

    @PUT
    @Timed
    @Consumes(MediaType.APPLICATION_JSON)
    public CompletionStage<Response> addPerson(@NotNull @Valid Person person) {
        return async.complete(dao.save(person)).thenApply(v -> Response
                .created(UriBuilder.fromResource(PersonResource.class).path("{id}").build(person.id()))
                .entity(person)
                .build());
    }

    @GET
    @Timed
    @Path("/count")
    public CompletionStage<Map<String, Long>> getPersonCount() {
        return async.complete(dao.count()).thenApply(count -> Map.of("count", count));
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
