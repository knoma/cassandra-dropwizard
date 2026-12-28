package com.knoma.web.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.cassandra.CassandraFactory;
import io.dropwizard.core.Configuration;
import io.dropwizard.util.Duration;

public class WebConfig extends Configuration {

    private final String version;
    private final CassandraFactory cassandra;
    private final Duration requestDeadline;

    @JsonCreator
    public WebConfig(
            @JsonProperty("version") String version,
            @JsonProperty("cassandra") CassandraFactory cassandra,
            @JsonProperty("requestDeadline") Duration requestDeadline
    ) {
        this.version = version;
        this.cassandra = cassandra;
        this.requestDeadline = requestDeadline != null ? requestDeadline : Duration.seconds(3);
    }

    public String getVersion() {
        return version;
    }

    public CassandraFactory getCassandraFactory() {
        return cassandra;
    }

    /** Time budget for a whole request; keep it above the driver's per-query timeout. */
    public Duration getRequestDeadline() {
        return requestDeadline;
    }
}
