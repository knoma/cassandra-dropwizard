package com.knoma.web.errors;

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeoutException;

/** A request that ran past its deadline ({@code AsyncCompletion}) is a 503: the client may retry. */
@Provider
public class DeadlineExceededMapper implements ExceptionMapper<TimeoutException> {

    private static final Logger LOG = LoggerFactory.getLogger(DeadlineExceededMapper.class);

    @Override
    public Response toResponse(TimeoutException exception) {
        LOG.warn("Request deadline exceeded");
        return ServiceUnavailable.response("Request deadline exceeded, please retry");
    }
}
