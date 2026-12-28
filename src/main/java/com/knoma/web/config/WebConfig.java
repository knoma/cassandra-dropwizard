package com.knoma.web.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.cassandra.CassandraFactory;
import io.dropwizard.core.Configuration;
import io.dropwizard.util.Duration;
import jakarta.validation.constraints.Pattern;

public class WebConfig extends Configuration {

    private final String version;
    private final CassandraFactory cassandra;
    /** Unquoted CQL identifier rules: letters, digits and underscores, at most 48 characters. */
    @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{0,47}")
    private final String keyspace;
    private final Duration requestDeadline;
    private final Duration personCountRefresh;

    @JsonCreator
    public WebConfig(
            @JsonProperty("version") String version,
            @JsonProperty("cassandra") CassandraFactory cassandra,
            @JsonProperty("keyspace") String keyspace,
            @JsonProperty("requestDeadline") Duration requestDeadline,
            @JsonProperty("personCountRefresh") Duration personCountRefresh
    ) {
        this.version = version;
        this.cassandra = cassandra;
        this.keyspace = keyspace != null ? keyspace : "cass_drop";
        this.requestDeadline = requestDeadline != null ? requestDeadline : Duration.seconds(3);
        this.personCountRefresh = personCountRefresh != null ? personCountRefresh : Duration.seconds(30);
    }

    public String getVersion() {
        return version;
    }

    public CassandraFactory getCassandraFactory() {
        return cassandra;
    }

    /**
     * The keyspace holding the person table. docker compose runs a second app on {@code cass_drop_demo} for load
     * demos, so their data and its cleanup never touch the main table.
     */
    public String getKeyspace() {
        return keyspace;
    }

    /** Time budget for a whole request; keep it above the driver's per-query timeout. */
    public Duration getRequestDeadline() {
        return requestDeadline;
    }

    /** How often the person count is recounted in the background. */
    public Duration getPersonCountRefresh() {
        return personCountRefresh;
    }
}
