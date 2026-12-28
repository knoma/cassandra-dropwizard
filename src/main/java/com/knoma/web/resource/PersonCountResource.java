package com.knoma.web.resource;

import com.codahale.metrics.annotation.Timed;
import com.google.inject.Inject;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.count.PersonCount;
import com.knoma.web.count.PersonCountMonitor;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import java.util.concurrent.CompletionStage;

/**
 * The person count, served from {@link PersonCountMonitor}'s background refresh: {@code asOf} says how old it is.
 * {@code ?fresh=true} counts now, which scans the whole table.
 */
@Path("/person/count")
@Produces(MediaType.APPLICATION_JSON)
public class PersonCountResource {

    private final PersonCountMonitor monitor;
    private final AsyncCompletion async;

    @Inject
    public PersonCountResource(PersonCountMonitor monitor, AsyncCompletion async) {
        this.monitor = monitor;
        this.async = async;
    }

    @GET
    @Timed
    public CompletionStage<PersonCount> count(@QueryParam("fresh") @DefaultValue("false") boolean fresh) {
        return async.complete(fresh ? monitor.refresh() : monitor.latest());
    }
}
