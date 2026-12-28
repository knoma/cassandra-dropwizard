package com.knoma.web;

import com.codahale.metrics.InstrumentedExecutorService;
import com.codahale.metrics.MetricRegistry;
import com.datastax.oss.driver.api.core.CqlSession;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.config.WebConfig;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.dao.PersonMapperBuilder;
import io.dropwizard.cassandra.CassandraBundle;
import io.dropwizard.jersey.jackson.JsonProcessingExceptionMapper;
import ru.vyarus.dropwizard.guice.module.support.DropwizardAwareModule;

public class MainModule extends DropwizardAwareModule<WebConfig> {

    static final String KEYSPACE = "cass_drop";
    static final String PERSON_TABLE = "person";

    private final CassandraBundle<WebConfig> cassandraBundle;

    public MainModule(CassandraBundle<WebConfig> cassandraBundle) {
        this.cassandraBundle = cassandraBundle;
    }

    @Override
    protected void configure() {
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
