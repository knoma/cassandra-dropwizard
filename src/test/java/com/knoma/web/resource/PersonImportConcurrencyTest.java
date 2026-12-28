package com.knoma.web.resource;

import com.datastax.dse.driver.api.mapper.reactive.MappedReactiveResultSet;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.datastax.oss.driver.api.core.cql.BoundStatementBuilder;
import com.knoma.web.dao.PersonDAO;
import com.knoma.web.pojo.Person;
import io.dropwizard.jackson.Jackson;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/** The import's mapConcurrent runs writes in parallel, but never more than CONCURRENCY at once. */
public class PersonImportConcurrencyTest {

    /** Each save takes 20ms; records how many were in flight at the same time and which threads waited on them. */
    private static final class SlowSaveDao implements PersonDAO {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final Set<UUID> saved = ConcurrentHashMap.newKeySet();
        final Set<Boolean> callerIsVirtual = ConcurrentHashMap.newKeySet();
        final Set<Integer> ttls = ConcurrentHashMap.newKeySet();
        private final ExecutorService writes;

        SlowSaveDao(ExecutorService writes) {
            this.writes = writes;
        }

        @Override
        public CompletionStage<Void> saveWithTtl(Person person, int ttl) {
            ttls.add(ttl);
            callerIsVirtual.add(Thread.currentThread().isVirtual());
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            return CompletableFuture.runAsync(() -> {
                sleep(20);
                saved.add(person.id());
                inFlight.decrementAndGet();
            }, writes);
        }

        private static void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public CompletionStage<Void> save(Person person) {
            throw new UnsupportedOperationException(); // the import writes with saveWithTtl
        }

        @Override
        public CompletionStage<Person> findById(UUID id) {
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
    public void writesRunConcurrentlyUpToTheLimit() throws Exception {
        // One executor for all the fake writes (they stand in for the driver's I/O threads), closed when the test ends.
        try (ExecutorService writes = Executors.newVirtualThreadPerTaskExecutor()) {
            importAndCheck(new SlowSaveDao(writes));
        }
    }

    private static void importAndCheck(SlowSaveDao dao) throws Exception {
        PersonImportResource resource = new PersonImportResource(dao, Jackson.newObjectMapper());
        String ndjson = IntStream.range(0, 64)
                .mapToObj(i -> "{\"id\":\"" + UUID.randomUUID() + "\",\"firstName\":\"P" + i + "\"}")
                .collect(Collectors.joining("\n"));

        long start = System.nanoTime();
        var result = resource.importPersons(new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)), 600);
        long tookMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(result.get("imported"), is(64));
        assertThat(dao.saved.size(), is(64));
        assertThat(dao.maxInFlight.get(), allOf(greaterThan(1), lessThanOrEqualTo(PersonImportResource.CONCURRENCY)));
        assertThat(dao.callerIsVirtual, contains(true));
        assertThat(dao.ttls, contains(600)); // ?ttlSeconds reaches every write // mapConcurrent runs each write on a virtual thread
        // 64 writes x 20ms one by one would take >= 1280ms; 16 at a time takes about 80ms.
        assertThat(tookMillis, lessThan(1_000L));
    }
}
