package com.knoma.web.errors;

import io.dropwizard.jersey.errors.ErrorMessage;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** The 503 response for transient failures: Cassandra trouble or a missed request deadline. */
final class ServiceUnavailable {

    /** Seconds clients should wait before retrying. */
    static final int RETRY_AFTER_SECONDS = 1;

    private ServiceUnavailable() {
    }

    static Response response(String message) {
        return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
                .entity(new ErrorMessage(503, message))
                .build();
    }
}
