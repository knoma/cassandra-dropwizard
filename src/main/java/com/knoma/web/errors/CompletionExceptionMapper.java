package com.knoma.web.errors;

import com.datastax.oss.driver.api.core.DriverException;
import com.knoma.web.async.AsyncCompletion;
import io.dropwizard.jersey.errors.LoggingExceptionMapper;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

/**
 * Maps failed {@code CompletionStage}s from resources by their cause.
 * <p>
 * When a stage has already failed by the time the resource method returns, Jersey unwraps the
 * {@link CompletionException} itself before choosing a mapper. When it fails later, which is the normal case for a
 * Cassandra round trip, Jersey resumes the request with the {@code CompletionException} as it is, and Dropwizard's
 * catch-all mapper would turn every failure (a 503-worthy outage, a {@code BadRequestException}) into a 500.
 * This mapper gives both paths the same result.
 */
@Provider
public class CompletionExceptionMapper implements ExceptionMapper<CompletionException> {

    private final CassandraExceptionMapper cassandra = new CassandraExceptionMapper();
    private final DeadlineExceededMapper deadline = new DeadlineExceededMapper();

    /** Same handling as Dropwizard's default: a {@code WebApplicationException}'s own status, otherwise a logged 500. */
    private final LoggingExceptionMapper<Throwable> fallback = new LoggingExceptionMapper<>() {
    };

    @Override
    public Response toResponse(CompletionException exception) {
        return switch (AsyncCompletion.rootCause(exception)) {
            case DriverException driver -> cassandra.toResponse(driver);
            case TimeoutException timeout -> deadline.toResponse(timeout);
            case Throwable other -> fallback.toResponse(other);
        };
    }
}
