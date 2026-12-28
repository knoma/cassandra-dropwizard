package com.knoma.web.dao;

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

    /** Completes with {@code null} when no row matches. */
    @Select
    CompletionStage<Person> findById(UUID id);

    /** Upsert: Cassandra inserts and updates are the same operation. */
    @Insert
    CompletionStage<Void> save(Person person);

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
     * One page of all rows. {@code statement} sets the page size and the paging state of the
     * previous page; the iterable's {@code currentPage()} holds at most one page.
     */
    @Select
    CompletionStage<MappedAsyncPagingIterable<Person>> findAll(UnaryOperator<BoundStatementBuilder> statement);
}
