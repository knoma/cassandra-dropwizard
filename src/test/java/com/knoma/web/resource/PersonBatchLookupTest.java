package com.knoma.web.resource;

import com.datastax.dse.driver.api.mapper.reactive.MappedReactiveResultSet;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.datastax.oss.driver.api.core.cql.BoundStatementBuilder;
import com.knoma.web.async.AsyncCompletion;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.pojo.Person;
import com.knoma.web.pojo.PersonBatch;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/** The batch lookup issues every read before any of them completes, so they run in parallel, not one by one. */
public class PersonBatchLookupTest {

    /** Hands out futures that only complete when the test says so. */
    private static final class PendingReadsDao implements PersonDAO {
        final Map<UUID, CompletableFuture<Person>> pending = new ConcurrentHashMap<>();

        @Override
        public CompletionStage<Person> findById(UUID id) {
            return pending.computeIfAbsent(id, unused -> new CompletableFuture<>());
        }

        @Override
        public CompletionStage<Void> save(Person person) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<Void> saveWithTtl(Person person, int ttl) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<Boolean> createIfAbsent(Person person, int ttl) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<Void> deleteById(UUID id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<Long> count() {
            throw new UnsupportedOperationException();
        }

        @Override
        public MappedReactiveResultSet<Person> findAllReactive() {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<MappedAsyncPagingIterable<Person>> findAll(UnaryOperator<BoundStatementBuilder> statement) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<MappedAsyncPagingIterable<Person>> findByLastName(
                String lastName, UnaryOperator<BoundStatementBuilder> statement) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    public void readsAreIssuedConcurrently() {
        PendingReadsDao dao = new PendingReadsDao();
        PersonResource resource = new PersonResource(dao, new AsyncCompletion(Runnable::run, Duration.ofSeconds(5)));
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();

        CompletableFuture<PersonBatch> result = resource.getPersonsById(a + "," + b + "," + c).toCompletableFuture();

        // All three reads are in flight and the batch is waiting for them.
        assertThat(dao.pending.keySet(), containsInAnyOrder(a, b, c));
        assertThat(result.isDone(), is(false));

        // They may finish in any order; the response keeps the requested order.
        dao.pending.get(c).complete(new Person(c, "C", "C", null));
        dao.pending.get(a).complete(new Person(a, "A", "A", null));
        assertThat(result.isDone(), is(false));
        dao.pending.get(b).complete(null);

        PersonBatch batch = result.join();
        assertThat(batch.items().stream().map(Person::id).toList(), contains(a, c));
        assertThat(batch.missing(), contains(b));
    }
}
