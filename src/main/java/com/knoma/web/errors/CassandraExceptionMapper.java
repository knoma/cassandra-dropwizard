package com.knoma.web.errors;

import com.datastax.oss.driver.api.core.AllNodesFailedException;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.servererrors.BootstrappingException;
import com.datastax.oss.driver.api.core.servererrors.OverloadedException;
import com.datastax.oss.driver.api.core.servererrors.ReadTimeoutException;
import com.datastax.oss.driver.api.core.servererrors.UnavailableException;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;
import io.dropwizard.jersey.errors.ErrorMessage;
import io.dropwizard.jersey.errors.LoggingExceptionMapper;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cassandra being unreachable, overloaded or short of replicas is transient, so clients get {@code 503} and can
 * retry. Any other driver error is a logged {@code 500}, as Dropwizard does for unmapped exceptions.
 * <p>
 * Jersey calls this directly for stages that had already failed when the resource method returned; for stages that
 * fail later, {@link CompletionExceptionMapper} unwraps the cause and delegates here.
 */
@Provider
public class CassandraExceptionMapper implements ExceptionMapper<DriverException> {

    private static final Logger LOG = LoggerFactory.getLogger(CassandraExceptionMapper.class);

    private final LoggingExceptionMapper<Throwable> fallback = new LoggingExceptionMapper<>() {
    };

    @Override
    public Response toResponse(DriverException exception) {
        return switch (exception) {
            case AllNodesFailedException _, // includes NoNodeAvailableException
                 DriverTimeoutException _,
                 UnavailableException _,
                 ReadTimeoutException _,
                 WriteTimeoutException _,
                 OverloadedException _,
                 BootstrappingException _ -> cassandraUnavailable(exception);
            default -> fallback.toResponse(exception);
        };
    }

    private static Response cassandraUnavailable(DriverException exception) {
        // Expected during outages; a stack trace per request would only add noise.
        LOG.warn("Cassandra unavailable: {}", exception.toString());
        return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(new ErrorMessage(503, "Cassandra is temporarily unavailable, please retry"))
                .build();
    }
}
