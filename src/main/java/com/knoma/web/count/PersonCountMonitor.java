package com.knoma.web.count;

import com.codahale.metrics.Gauge;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.codahale.metrics.InstrumentedScheduledExecutorService;
import com.codahale.metrics.MetricRegistry;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.config.WebConfig;
import com.knoma.web.dao.PersonDAO;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.lifecycle.Managed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the person count fresh in the background, so serving it doesn't scan the table on every request.
 * <ul>
 *   <li>A Dropwizard-managed, metrics-instrumented scheduled executor recounts every {@code personCountRefresh}
 *   (fixed delay, so refreshes never overlap). It starts and stops with the application ({@link Managed}).</li>
 *   <li>The latest count is the {@value #GAUGE} gauge in {@code /metrics}.</li>
 *   <li>A failed refresh keeps the previous count; its {@code asOf} shows how stale it is.</li>
 * </ul>
 */
@Singleton
public class PersonCountMonitor implements Managed {

    public static final String GAUGE = "persons.count";
    static final String EXECUTOR = "person-count-refresh";

    private static final Logger LOG = LoggerFactory.getLogger(PersonCountMonitor.class);

    private final PersonDAO dao;
    private final ScheduledExecutorService scheduler;
    private final long refreshMillis;
    private final AtomicReference<PersonCount> latest = new AtomicReference<>();
    private ScheduledFuture<?> refreshing;

    @Inject
    public PersonCountMonitor(PersonDAO dao, Environment environment, WebConfig config) {
        this(dao,
                new InstrumentedScheduledExecutorService(
                        environment.lifecycle().scheduledExecutorService(EXECUTOR + "-%d").threads(1).build(),
                        environment.metrics(), EXECUTOR),
                config.getPersonCountRefresh().toJavaDuration(),
                environment.metrics());
    }

    public PersonCountMonitor(PersonDAO dao, ScheduledExecutorService scheduler, Duration refresh, MetricRegistry metrics) {
        this.dao = dao;
        this.scheduler = scheduler;
        this.refreshMillis = refresh.toMillis();
        metrics.register(GAUGE, (Gauge<Long>) () -> {
            PersonCount count = latest.get();
            return count != null ? count.count() : null;
        });
    }

    @Override
    public void start() {
        refreshing = scheduler.scheduleWithFixedDelay(this::scheduledRefresh, 0, refreshMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        if (refreshing != null) {
            refreshing.cancel(false);
        }
        // The executor itself is shut down by Dropwizard's lifecycle.
    }

    /** The latest count; counts live the first time, before any refresh has finished. */
    public CompletionStage<PersonCount> latest() {
        PersonCount count = latest.get();
        return count != null ? CompletableFuture.completedFuture(count) : refresh();
    }

    /** Counts now and remembers the result. */
    public CompletionStage<PersonCount> refresh() {
        return dao.count().thenApply(rows -> {
            PersonCount count = new PersonCount(rows, Instant.now());
            latest.set(count);
            return count;
        });
    }

    private void scheduledRefresh() {
        try {
            // Blocking is fine on this dedicated thread, and it keeps refreshes from overlapping.
            refresh().toCompletableFuture().join();
        } catch (RuntimeException e) {
            // Never let an exception escape: it would cancel all future refreshes.
            LOG.warn("Person count refresh failed, keeping the previous count: {}",
                    AsyncCompletion.rootCause(e).toString());
        }
    }
}
