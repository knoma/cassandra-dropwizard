package com.knoma.web.resource;

import com.codahale.metrics.Meter;
import com.codahale.metrics.MetricRegistry;
import com.codahale.metrics.annotation.Timed;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.inject.Inject;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.async.BlockingSubscriber;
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
 * <p>
 * Both exports count the rows they read from Cassandra and write in the {@value #ROWS_METER} meter. Comparing it
 * with what a slow client has received shows the backpressure: see examples/backpressure.sh.
 */
@Path("/person/export")
public class PersonExportResource {

    public static final String NDJSON = "application/x-ndjson";
    static final int DEFAULT_PAGE_SIZE = 500;
    static final int MAX_PAGE_SIZE = 5000;
    static final int DEFAULT_WINDOW = 256;
    /** Rows both exports have read from Cassandra and written to a response. */
    public static final String ROWS_METER = "person-export.rows";

    private static final Logger LOG = LoggerFactory.getLogger(PersonExportResource.class);

    private final PersonDAO dao;
    private final AsyncCompletion async;
    private final ObjectWriter writer;
    private final Meter rowsMeter;

    @Inject
    public PersonExportResource(PersonDAO dao, AsyncCompletion async, ObjectMapper mapper, MetricRegistry metrics) {
        this.dao = dao;
        this.async = async;
        this.writer = mapper.writerFor(Person.class);
        this.rowsMeter = metrics.meter(ROWS_METER);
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

    /**
     * The same export, built on the driver's Reactive Streams API instead of explicit paging. {@code window} is how
     * many rows may be requested ahead of the writer (see {@link BlockingSubscriber}). The driver turns that demand
     * into page fetches, so memory stays at about one page plus the window.
     */
    @GET
    @Timed
    @Path("/reactive")
    @Produces(NDJSON)
    public CompletionStage<Response> exportReactive(
            @QueryParam("window") @DefaultValue("" + DEFAULT_WINDOW) int window) {
        if (window < 1 || window > MAX_PAGE_SIZE) {
            throw new BadRequestException("window must be between 1 and " + MAX_PAGE_SIZE);
        }
        BlockingSubscriber<Person> rows = new BlockingSubscriber<>(window);
        dao.findAllReactive().subscribe(rows);
        // Wait for the first row (or the end) within the deadline, so an early failure is still a 503.
        return async.complete(rows.started())
                .thenApply(started -> Response.ok((StreamingOutput) out -> writeAll(rows, window, out))
                        .type(NDJSON)
                        .build())
                .whenComplete((response, error) -> {
                    if (error != null) {
                        rows.cancel(); // deadline or failure: stop the query
                    }
                });
    }

    private void writeAll(BlockingSubscriber<Person> rows, int window, OutputStream out) throws IOException {
        long written = 0;
        try {
            for (Person person = rows.next(); person != null; person = rows.next()) {
                out.write(writer.writeValueAsBytes(person));
                out.write('\n');
                rowsMeter.mark();
                if (++written % window == 0) {
                    out.flush();
                }
            }
            out.flush();
        } catch (CompletionException e) {
            LOG.warn("Reactive export aborted after {} rows: {}", written, AsyncCompletion.rootCause(e).toString());
            throw new IOException("Export aborted after " + written + " rows", AsyncCompletion.rootCause(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Export interrupted after " + written + " rows", e);
        } finally {
            rows.cancel(); // no-op once complete; stops the query if the client disconnected mid-stream
        }
    }

    private void writeAll(MappedAsyncPagingIterable<Person> firstPage, OutputStream out) throws IOException {
        MappedAsyncPagingIterable<Person> page = firstPage;
        long rows = 0;
        try {
            while (true) {
                for (Person person : page.currentPage()) {
                    out.write(writer.writeValueAsBytes(person));
                    out.write('\n');
                    rowsMeter.mark();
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
