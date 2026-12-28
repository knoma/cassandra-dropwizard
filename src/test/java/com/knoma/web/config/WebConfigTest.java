package com.knoma.web.config;

import io.dropwizard.jersey.validation.Validators;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

public class WebConfigTest {

    private final Validator validator = Validators.newValidator();

    @Test
    public void keyspaceDefaultsToCassDrop() {
        WebConfig config = new WebConfig(null, null, null, null, null);
        assertThat(config.getKeyspace(), is("cass_drop"));
        assertThat(validator.validate(config), empty());
    }

    @Test
    public void keyspaceMustBeAPlainCqlIdentifier() {
        // The keyspace goes into CQL statements, so anything but a plain identifier is rejected at startup.
        for (String bad : new String[] {"cass-drop", "1cass", "cass_drop; DROP TABLE x", "k".repeat(49)}) {
            Set<ConstraintViolation<WebConfig>> violations = validator.validate(new WebConfig(null, null, bad, null, null));
            assertThat(bad, violations, hasSize(1));
            assertThat(violations.iterator().next().getPropertyPath().toString(), is("keyspace"));
        }
        assertThat(validator.validate(new WebConfig(null, null, "cass_drop_demo", null, null)), empty());
    }
}
