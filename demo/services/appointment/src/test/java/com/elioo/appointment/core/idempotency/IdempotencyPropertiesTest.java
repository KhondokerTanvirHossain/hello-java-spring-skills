package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * {@code elioo.idempotency.table} (P44, P51): the service's own table by default, {@code platform.idempotency_key} in a
 * service with tenancy; the name goes into the store's SQL, so nothing but {@code <schema>.idempotency_key} is taken.
 */
@DisplayName("IdempotencyProperties")
class IdempotencyPropertiesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(IdempotencyProperties.class)
    static class Bound {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Bound.class)
            .withPropertyValues("elioo.idempotency.ttl=24h", "elioo.idempotency.cleanup-interval=10m");

    @Test
    @DisplayName("the default table is the service's own")
    void defaultIsTheServicesTable() {
        runner.run(context -> assertThat(context.getBean(IdempotencyProperties.class).table())
                .isEqualTo("appointment.idempotency_key"));
    }

    @Test
    @DisplayName("the platform table is taken")
    void platformTableIsTaken() {
        runner.withPropertyValues("elioo.idempotency.table=platform.idempotency_key")
                .run(context -> assertThat(context.getBean(IdempotencyProperties.class).table())
                        .isEqualTo("platform.idempotency_key"));
    }

    @Test
    @DisplayName("another table, or anything that is no plain name, is refused")
    void otherNamesAreRefused() {
        runner.withPropertyValues("elioo.idempotency.table=platform.outbox_event")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("elioo.idempotency.table=platform.idempotency_key; DROP TABLE x")
                .run(context -> assertThat(context).hasFailed());
    }
}
