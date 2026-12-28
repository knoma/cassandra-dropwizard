package com.knoma.web;

import com.knoma.web.config.WebConfig;
import io.dropwizard.cassandra.CassandraBundle;
import io.dropwizard.cassandra.CassandraFactory;
import io.dropwizard.configuration.EnvironmentVariableSubstitutor;
import io.dropwizard.configuration.SubstitutingSourceProvider;
import io.dropwizard.core.Application;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import ru.vyarus.dropwizard.guice.GuiceBundle;

/**
 * Wiring happens in {@link #initialize}; there is nothing left for {@link #run} to do.
 * <ul>
 *   <li>The Cassandra bundle comes first: it opens the session, which {@link MainModule} hands to Guice.</li>
 *   <li>Guicey's classpath scan ({@code enableAutoConfig}) finds and installs everything under this package that
 *   Dropwizard needs to know about: Jersey resources ({@code @Path}), {@code @Provider}s such as the exception
 *   mappers, {@code Managed} objects, admin {@code Task}s and health checks. Adding one is adding a class.</li>
 *   <li>Guicey builds the injector in {@code Stage.PRODUCTION}, so every singleton is created at startup. That is
 *   what makes a missing SAI index fail the start rather than the first search: the DAO prepares its statements
 *   when it is created.</li>
 * </ul>
 * To see what Guicey installed and in which order, start with {@code -Dguicey.hooks=diagnostic}.
 */
public class WebApp extends Application<WebConfig> {

    public static void main(String[] args) throws Exception {
        new WebApp().run(args);
    }

    private final CassandraBundle<WebConfig> cassandraBundle = new CassandraBundle<>() {
        @Override
        public CassandraFactory getCassandraFactory(WebConfig configuration) {
            return configuration.getCassandraFactory();
        }
    };

    @Override
    public void initialize(Bootstrap<WebConfig> bootstrap) {
        // ${VAR:-default} in config.yml; false = a missing variable without a default is left as is, not an error
        bootstrap.setConfigurationSourceProvider(new SubstitutingSourceProvider(
                bootstrap.getConfigurationSourceProvider(), new EnvironmentVariableSubstitutor(false)));

        bootstrap.addBundle(cassandraBundle);
        bootstrap.addBundle(GuiceBundle.builder()
                .enableAutoConfig() // scans this class's package
                .modules(new MainModule(cassandraBundle))
                .build());
    }

    @Override
    public void run(WebConfig config, Environment env) {
        // everything is installed by the bundles and Guicey's classpath scan
    }
}
