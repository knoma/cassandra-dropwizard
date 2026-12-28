package com.knoma.web.pojo;

import com.datastax.oss.driver.api.mapper.annotations.Entity;
import com.datastax.oss.driver.api.mapper.annotations.NamingStrategy;
import com.datastax.oss.driver.api.mapper.annotations.PartitionKey;
import com.datastax.oss.driver.api.mapper.annotations.PropertyStrategy;
import com.datastax.oss.driver.api.mapper.entity.naming.GetterStyle;
import com.datastax.oss.driver.api.mapper.entity.naming.NamingConvention;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/**
 * A row of {@code <keyspace>.person} ({@code cass_drop} by default). The mapper reads records through their accessors (FLUENT getters) and
 * builds them with the canonical constructor (immutable entity); Jackson handles records natively.
 */
@Entity
@PropertyStrategy(mutable = false, getterStyle = GetterStyle.FLUENT)
@NamingStrategy(convention = NamingConvention.SNAKE_CASE_INSENSITIVE)
public record Person(
        @NotNull UUID id,
        String firstName,
        String lastName,
        @Email String email) {

    // Declared here rather than on the component, which would put it on both the field and the accessor.
    @PartitionKey
    public UUID id() {
        return id;
    }
}
