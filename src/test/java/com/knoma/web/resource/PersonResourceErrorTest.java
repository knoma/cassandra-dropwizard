package com.knoma.web.resource;

import com.codahale.metrics.MetricRegistry;
import com.datastax.dse.driver.api.mapper.reactive.MappedReactiveResultSet;
import com.datastax.oss.driver.api.core.cql.ColumnDefinitions;
import com.datastax.oss.driver.api.core.cql.ExecutionInfo;
import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.datastax.oss.driver.api.core.NoNodeAvailableException;
import com.datastax.oss.driver.api.core.RequestThrottlingException;
import com.datastax.oss.driver.api.core.cql.BoundStatementBuilder;
import com.datastax.oss.driver.api.core.servererrors.OverloadedException;
import com.datastax.oss.driver.api.core.servererrors.ProtocolError;
import com.datastax.oss.driver.api.core.servererrors.ReadTimeoutException;
import com.datastax.oss.driver.api.core.servererrors.UnavailableException;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;
import com.datastax.oss.driver.api.core.servererrors.WriteType;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.count.PersonCountMonitor;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.errors.CassandraExceptionMapper;
import com.knoma.web.errors.CompletionExceptionMapper;
import com.knoma.web.errors.DeadlineExceededMapper;
import com.knoma.web.pojo.Person;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.jersey.errors.ErrorMessage;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.testing.junit5.ResourceExtension;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.test.grizzly.GrizzlyTestContainerFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * How Cassandra failures surface to clients. Runs the resource on a Grizzly HTTP server against a DAO whose futures
 * fail, so no Cassandra is needed and failures that are hard to provoke for real (timeouts, outages) can be tested.
 * (Jersey's default in-memory test container can't suspend async requests, so it can't run {@code FAILS_LATER}.)
 * <p>
 * Every case runs twice, because Jersey handles a failed stage differently depending on whether it had already
 * failed when the resource method returned ({@link Completion#ALREADY_FAILED}) or fails afterwards
 * ({@link Completion#FAILS_LATER}, which is what a real Cassandra round trip does).
 */
@ExtendWith(DropwizardExtensionsSupport.class)
public class PersonResourceErrorTest {

    enum Completion {
        ALREADY_FAILED(Runnable::run),
        FAILS_LATER(CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));

        final Executor responses;

        Completion(Executor responses) {
            this.responses = responses;
        }
    }

    private static final Duration DEADLINE = Duration.ofMillis(300);

    /** What the DAO's futures fail with; {@code null} means they never complete. */
    private static final AtomicReference<Throwable> FAILURE = new AtomicReference<>();

    private static final ResourceExtension ALREADY_FAILED = resource(Completion.ALREADY_FAILED);
    private static final ResourceExtension FAILS_LATER = resource(Completion.FAILS_LATER);

    private static ResourceExtension resource(Completion completion) {
        return ResourceExtension.builder()
                .setTestContainerFactory(new GrizzlyTestContainerFactory())
                .addResource(new PersonResource(new FailingPersonDao(), new AsyncCompletion(completion.responses, DEADLINE)))
                .addResource(new PersonCountResource(new PersonCountMonitor(new FailingPersonDao(),
                        Executors.newSingleThreadScheduledExecutor(), Duration.ofSeconds(30), new MetricRegistry()),
                        new AsyncCompletion(completion.responses, DEADLINE)))
                .addResource(new PersonImportResource(new FailingPersonDao(), Jackson.newObjectMapper()))
                .addResource(new PersonExportResource(new FailingPersonDao(),
                        new AsyncCompletion(completion.responses, DEADLINE), Jackson.newObjectMapper(),
                        new MetricRegistry()))
                .addProvider(CassandraExceptionMapper.class)
                .addProvider(DeadlineExceededMapper.class)
                .addProvider(CompletionExceptionMapper.class)
                .build();
    }

    private static ResourceExtension resource(Completion completion, Throwable failure) {
        FAILURE.set(failure);
        return completion == Completion.ALREADY_FAILED ? ALREADY_FAILED : FAILS_LATER;
    }

    static Stream<Arguments> cassandraUnavailable() {
        List<Throwable> failures = List.of(
                new NoNodeAvailableException(),
                new DriverTimeoutException("Query timed out after PT2S"),
                new UnavailableException(null, DefaultConsistencyLevel.QUORUM, 2, 1),
                new ReadTimeoutException(null, DefaultConsistencyLevel.QUORUM, 1, 2, false),
                new WriteTimeoutException(null, DefaultConsistencyLevel.QUORUM, 1, 2, WriteType.SIMPLE),
                new OverloadedException(null),
                new RequestThrottlingException("The session has too many queued requests"));
        return Stream.of(Completion.values())
                .flatMap(completion -> failures.stream().map(failure -> Arguments.of(completion, failure)));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cassandraUnavailable")
    public void cassandraUnavailableIs503(Completion completion, Throwable failure) {
        ResourceExtension resource = resource(completion, failure);

        for (Response response : List.of(
                resource.target("/person/" + UUID.randomUUID()).request().get(),
                resource.target("/person/count").request().get(),
                resource.target("/person/count").queryParam("fresh", true).request().get(),
                resource.target("/person").queryParam("ids", UUID.randomUUID() + "," + UUID.randomUUID()).request().get(),
                resource.target("/person/all").request().get(),
                resource.target("/person/search").queryParam("lastName", "Lovelace").request().get(),
                resource.target("/person/export").request().get(),
                resource.target("/person/export/reactive").request().get(),
                resource.target("/person/import").request().post(Entity.entity(
                        "{\"id\":\"" + UUID.randomUUID() + "\"}", PersonExportResource.NDJSON)),
                resource.target("/person/" + UUID.randomUUID()).request().delete(),
                resource.target("/person").request()
                        .put(Entity.json(new Person(UUID.randomUUID(), "A", "B", "a@example.com"))),
                resource.target("/person").request()
                        .post(Entity.json(new Person(UUID.randomUUID(), "A", "B", "a@example.com"))))) {
            assertThat(response.getStatus(), is(503));
            assertThat(response.readEntity(ErrorMessage.class).getMessage(), containsString("temporarily unavailable"));
        }
    }

    @ParameterizedTest
    @EnumSource(Completion.class)
    public void otherDriverErrorsAre500(Completion completion) {
        Response response = resource(completion, new ProtocolError(null, "Something unexpected"))
                .target("/person/count").request().get();

        assertThat(response.getStatus(), is(500));
        assertThat(response.readEntity(ErrorMessage.class).getMessage(), startsWith("There was an error processing"));
    }

    @ParameterizedTest
    @EnumSource(Completion.class)
    public void unexpectedErrorsAre500(Completion completion) {
        Response response = resource(completion, new IllegalStateException("bug"))
                .target("/person/" + UUID.randomUUID()).request().get();

        assertThat(response.getStatus(), is(500));
    }

    @ParameterizedTest
    @EnumSource(Completion.class)
    public void pageTokenRejectedByCassandraIs400(Completion completion) {
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[]{1, 2, 3});

        Response response = resource(completion, new ProtocolError(null, "Invalid value for the paging state"))
                .target("/person/all").queryParam("pageToken", token).request().get();

        assertThat(response.getStatus(), is(400));
        assertThat(response.readEntity(ErrorMessage.class).getMessage(), is("Invalid pageToken"));
    }

    @ParameterizedTest
    @EnumSource(Completion.class)
    public void protocolErrorWithoutPageTokenIs500(Completion completion) {
        Response response = resource(completion, new ProtocolError(null, "Invalid value for the paging state"))
                .target("/person/all").request().get();

        assertThat(response.getStatus(), is(500));
    }

    @ParameterizedTest
    @EnumSource(Completion.class)
    public void missedDeadlineIs503(Completion completion) {
        long start = System.nanoTime();
        Response response = resource(completion, null).target("/person/" + UUID.randomUUID()).request().get();
        long tookMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(response.getStatus(), is(503));
        assertThat(response.getHeaderString("Retry-After"), is("1"));
        assertThat(response.readEntity(ErrorMessage.class).getMessage(), containsString("deadline"));
        assertThat(tookMillis, allOf(greaterThanOrEqualTo(DEADLINE.toMillis()), lessThan(5_000L)));
    }

    /** A reactive result that fails with {@code failure}, or never signals anything when it is {@code null}. */
    private record FailingRows(Throwable failure) implements MappedReactiveResultSet<Person> {
        @Override
        public void subscribe(Subscriber<? super Person> subscriber) {
            subscriber.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                }

                @Override
                public void cancel() {
                }
            });
            if (failure != null) {
                subscriber.onError(failure);
            }
        }

        @Override
        public Publisher<? extends ColumnDefinitions> getColumnDefinitions() {
            return subscriber -> { };
        }

        @Override
        public Publisher<? extends ExecutionInfo> getExecutionInfos() {
            return subscriber -> { };
        }

        @Override
        public Publisher<Boolean> wasApplied() {
            return subscriber -> { };
        }
    }

    /** Every call fails with {@link #FAILURE}, or never completes when it is {@code null}. */
    private static final class FailingPersonDao implements PersonDAO {

        private static <T> CompletionStage<T> fail() {
            Throwable failure = FAILURE.get();
            return failure != null ? CompletableFuture.failedFuture(failure) : new CompletableFuture<>();
        }

        @Override
        public CompletionStage<Person> findById(UUID id) {
            return fail();
        }

        @Override
        public CompletionStage<Void> save(Person person) {
            return fail();
        }

        @Override
        public CompletionStage<Void> saveWithTtl(Person person, int ttl) {
            return fail();
        }

        @Override
        public CompletionStage<Boolean> createIfAbsent(Person person, int ttl) {
            return fail();
        }

        @Override
        public CompletionStage<Void> deleteById(UUID id) {
            return fail();
        }

        @Override
        public CompletionStage<Long> count() {
            return fail();
        }

        @Override
        public MappedReactiveResultSet<Person> findAllReactive() {
            return new FailingRows(FAILURE.get());
        }

        @Override
        public CompletionStage<MappedAsyncPagingIterable<Person>> findAll(UnaryOperator<BoundStatementBuilder> statement) {
            return fail();
        }

        @Override
        public CompletionStage<MappedAsyncPagingIterable<Person>> findByLastName(
                String lastName, UnaryOperator<BoundStatementBuilder> statement) {
            return fail();
        }
    }
}
