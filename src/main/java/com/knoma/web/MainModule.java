package com.knoma.web;

import com.codahale.metrics.InstrumentedExecutorService;
import com.codahale.metrics.MetricRegistry;
import com.datastax.oss.driver.api.core.CqlSession;
import com.google.inject.Provides;
import jakarta.inject.Singleton;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.config.WebConfig;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.dao.PersonMapperBuilder;
import io.dropwizard.cassandra.CassandraBundle;
import io.dropwizard.jersey.jackson.JsonProcessingExceptionMapper;
import ru.vyarus.dropwizard.guice.module.support.DropwizardAwareModule;

/**
 * The objects that need building, rather than just constructing: the Cassandra session and DAO, the response
 * executor and the metric registry. Everything else is a plain class with an {@code @Inject} constructor, which
 * Guice builds on demand, and which Guicey's classpath scan installs if Dropwizard needs to know about it.
 */
public class MainModule extends DropwizardAwareModule<WebConfig> {

    static final String KEYSPACE = "cass_drop";
    static final String PERSON_TABLE = "person";

    private final CassandraBundle<WebConfig> cassandraBundle;

    public MainModule(CassandraBundle<WebConfig> cassandraBundle) {
        this.cassandraBundle = cassandraBundle;
    }

    @Override
    protected void configure() {
        // Fail at startup on a dependency cycle instead of quietly injecting a proxy (Guice's default).
        binder().disableCircularProxies();
        // Malformed JSON: 400 with the parser's message (where and what), not just "Unable to process JSON".
        environment().jersey().register(new JsonProcessingExceptionMapper(true));
    }

    @Provides
    @Singleton
    public CqlSession provideCqlSession() {
        return cassandraBundle.getSession();
    }

    /** Built once: creating a DAO prepares all of its statements. */
    @Provides
    @Singleton
    public PersonDAO providePersonDao(CqlSession session) {
        return new PersonMapperBuilder(session).build().personDao(KEYSPACE, PERSON_TABLE);
    }

    /** Responses finish on virtual threads; Dropwizard shuts the executor down with the application. */
    @Provides
    @Singleton
    public AsyncCompletion provideAsyncCompletion() {
        // Instrumented: submitted/running/completed and task durations appear in /metrics as person-responses.*
        return new AsyncCompletion(
                new InstrumentedExecutorService(
                        environment().lifecycle().virtualExecutorService(AsyncCompletion.RESPONSE_EXECUTOR),
                        environment().metrics(), AsyncCompletion.RESPONSE_EXECUTOR),
                configuration().getRequestDeadline().toJavaDuration());
    }

    /** Dropwizard's registry (/metrics on the admin port), for resources that record their own metrics. */
    @Provides
    @Singleton
    public MetricRegistry provideMetricRegistry() {
        return environment().metrics();
    }
}
