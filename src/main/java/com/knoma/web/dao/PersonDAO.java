package com.knoma.web.dao;

import com.datastax.dse.driver.api.mapper.reactive.MappedReactiveResultSet;
import com.datastax.oss.driver.api.core.cql.BoundStatementBuilder;
import com.datastax.oss.driver.api.mapper.annotations.Dao;
import com.datastax.oss.driver.api.mapper.annotations.Delete;
import com.datastax.oss.driver.api.mapper.annotations.Insert;
import com.datastax.oss.driver.api.mapper.annotations.Query;
import com.datastax.oss.driver.api.mapper.annotations.Select;
import com.datastax.oss.driver.api.mapper.annotations.StatementAttributes;
import com.datastax.oss.driver.api.core.MappedAsyncPagingIterable;
import com.knoma.web.pojo.Person;

import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.UnaryOperator;

/**
 * Keyspace and table come from {@link PersonMapper#personDao}; no query hardcodes them.
 */
@Dao
public interface PersonDAO {

    /**
     * Completes with {@code null} when no row matches. Idempotent, so the driver may retry it and send speculative
     * executions to another replica. Writes stay non-idempotent: replaying one could overwrite a newer write.
     */
    @Select
    @StatementAttributes(idempotence = true)
    CompletionStage<Person> findById(UUID id);

    /** Upsert: Cassandra inserts and updates are the same operation. */
    @Insert
    CompletionStage<Void> save(Person person);

    /** Upsert that expires after {@code ttl} seconds ({@code USING TTL}); 0 means never. Used by the bulk import. */
    @Insert(ttl = ":ttl")
    CompletionStage<Void> saveWithTtl(Person person, int ttl);

    /**
     * Create-only insert: a lightweight transaction ({@code INSERT ... IF NOT EXISTS}, Paxos under the hood).
     * Completes with {@code false} when a row with this id already exists, which is left unchanged.
     * {@code ttl} is in seconds; 0 means the row never expires.
     * <p>
     * Mixing LWT and plain writes on the same row is a known Cassandra pitfall: a plain write (like {@link #save}) can
     * race with Paxos and produce surprising results. Use one style per row in production.
     */
    @Insert(ifNotExists = true, ttl = ":ttl")
    CompletionStage<Boolean> createIfAbsent(Person person, int ttl);

    /** Idempotent: deleting a missing row is not an error. */
    @Delete(entityClass = Person.class)
    CompletionStage<Void> deleteById(UUID id);

    /**
     * Full-table scan across the cluster. Runs under the {@code full-scan} execution profile (application.conf): a
     * longer timeout, and no WARN for Cassandra's "aggregation query used without partition key" on every run.
     */
    @Query("SELECT count(*) FROM ${qualifiedTableId}")
    @StatementAttributes(executionProfileName = "full-scan")
    CompletionStage<Long> count();

    /**
     * All rows as a Reactive Streams publisher. The driver fetches further pages only as the subscriber signals
     * demand, so a slow consumer slows the reads (see {@code BlockingSubscriber}).
     */
    @Select
    @StatementAttributes(idempotence = true)
    MappedReactiveResultSet<Person> findAllReactive();

    /**
     * One page of all rows. {@code statement} sets the page size and the paging state of the
     * previous page; the iterable's {@code currentPage()} holds at most one page.
     */
    @Select
    @StatementAttributes(idempotence = true)
    CompletionStage<MappedAsyncPagingIterable<Person>> findAll(UnaryOperator<BoundStatementBuilder> statement);

    /**
     * One page of the persons with this last name. Without an index this query would need {@code ALLOW FILTERING}
     * (a full scan); the SAI index {@code person_last_name_sai} in db.cql serves it instead. The index was created
     * case-insensitive and normalized, so the match ignores case and Unicode form.
     */
    @Select(customWhereClause = "last_name = :lastName")
    @StatementAttributes(idempotence = true)
    CompletionStage<MappedAsyncPagingIterable<Person>> findByLastName(
            String lastName, UnaryOperator<BoundStatementBuilder> statement);
}
