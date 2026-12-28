package com.knoma.web.resource;

import com.codahale.metrics.annotation.Timed;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.inject.Inject;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.pojo.Person;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Streams every person as NDJSON (one JSON object per line), however large the table is.
 * <ul>
 *   <li>The first page is read within the request deadline, so a Cassandra failure is still a proper error status
 *   (503) rather than a truncated 200.</li>
 *   <li>After that, the next page is fetched only once the current one has been written and flushed: memory stays at
 *   one page, and a slow client slows down the reads instead of filling the heap.</li>
 *   <li>The writing runs on a virtual thread (the response executor), so waiting for each page with a plain
 *   {@code join()} is cheap. Straight-line blocking code, no callback chain.</li>
 * </ul>
 * A failure after streaming has started can't change the status any more; the response is cut off instead.
 */
@Path("/person/export")
public class PersonExportResource {

    public static final String NDJSON = "application/x-ndjson";
    static final int DEFAULT_PAGE_SIZE = 500;
    static final int MAX_PAGE_SIZE = 5000;

    private static final Logger LOG = LoggerFactory.getLogger(PersonExportResource.class);

    private final PersonDAO dao;
    private final AsyncCompletion async;
    private final ObjectWriter writer;

    @Inject
    public PersonExportResource(PersonDAO dao, AsyncCompletion async, ObjectMapper mapper) {
        this.dao = dao;
        this.async = async;
        this.writer = mapper.writerFor(Person.class);
    }

    @GET
    @Timed
    @Produces(NDJSON)
    public CompletionStage<Response> export(
            @QueryParam("pageSize") @DefaultValue("" + DEFAULT_PAGE_SIZE) int pageSize) {
        // Checked here rather than with @Min/@Max: Dropwizard's validation-error response has no content type of its
        // own and can't be written as NDJSON, so it would turn into a 500.
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new BadRequestException("pageSize must be between 1 and " + MAX_PAGE_SIZE);
        }
        return async.complete(dao.findAll(statement -> statement.setPageSize(pageSize)))
                .thenApply(firstPage -> Response.ok((StreamingOutput) out -> writeAll(firstPage, out))
                        .type(NDJSON)
                        .build());
    }

    private void writeAll(MappedAsyncPagingIterable<Person> firstPage, OutputStream out) throws IOException {
        MappedAsyncPagingIterable<Person> page = firstPage;
        long rows = 0;
        try {
            while (true) {
                for (Person person : page.currentPage()) {
                    out.write(writer.writeValueAsBytes(person));
                    out.write('\n');
                    rows++;
                }
                out.flush(); // hand the page to the client before asking Cassandra for the next one
                if (!page.hasMorePages()) {
                    return;
                }
                page = page.fetchNextPage().toCompletableFuture().join();
            }
        } catch (CompletionException e) {
            LOG.warn("Export aborted after {} rows: {}", rows, AsyncCompletion.rootCause(e).toString());
            throw new IOException("Export aborted after " + rows + " rows", AsyncCompletion.rootCause(e));
        }
    }
}
