package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** {@code elioo.messaging.*} (spec §5.3): the relay's defaults hold without a property set, and the limits refuse. */
@DisplayName("MessagingProperties")
class MessagingPropertiesTest {

    private static final ValidatorFactory VALIDATORS = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = VALIDATORS.getValidator();

    @AfterAll
    static void closeValidators() {
        VALIDATORS.close();
    }

    /** Binds as Spring binds {@code @ConfigurationProperties}: the outbox table plus the given properties. */
    private static MessagingProperties bind(String... keyValues) {
        Map<String, String> source = new HashMap<>();
        source.put("elioo.messaging.outbox-table", "meds.outbox_event");
        for (int i = 0; i < keyValues.length; i += 2) {
            source.put(keyValues[i], keyValues[i + 1]);
        }
        return new Binder(new MapConfigurationPropertySource(source)).bind("elioo.messaging", MessagingProperties.class).get();
    }

    private static Set<ConstraintViolation<MessagingProperties>> violations(MessagingProperties properties) {
        return VALIDATOR.validate(properties);
    }

    @Test
    @DisplayName("defaults: off, relay on, every 200 ms, 500 rows, rows kept 7 days, housekeeping hourly")
    void defaults() {
        MessagingProperties properties = bind();

        assertThat(properties.enabled()).isFalse();
        assertThat(properties.relay().enabled()).isTrue();
        assertThat(properties.relay().interval()).isEqualTo(Duration.ofMillis(200));
        assertThat(properties.relay().batchSize()).isEqualTo(500);
        assertThat(properties.relay().lockId()).isNull();
        assertThat(properties.relay().retention()).isEqualTo(Duration.ofDays(7));
        assertThat(properties.relay().housekeepingInterval()).isEqualTo(Duration.ofHours(1));
        assertThat(properties.republishing()).isFalse();
        assertThat(violations(properties)).isEmpty();
    }

    @Test
    @DisplayName("the derived lock id is the same for one service and differs between two")
    void lockIdIsStablePerService() {
        MessagingProperties properties = bind();

        assertThat(properties.lockId("patient")).isEqualTo(bind().lockId("patient"));
        assertThat(properties.lockId("patient")).isNotEqualTo(properties.lockId("appointment"));
    }

    @Test
    @DisplayName("a configured lock id wins over the derived one")
    void configuredLockIdWins() {
        assertThat(bind("elioo.messaging.relay.lock-id", "4242").lockId("patient")).isEqualTo(4242L);
    }

    @Test
    @DisplayName("a batch above 5000 rows, or below 1, is refused")
    void batchSizeAbove5000Refused() {
        assertThat(violations(bind("elioo.messaging.relay.batch-size", "5000"))).isEmpty();
        assertThat(violations(bind("elioo.messaging.relay.batch-size", "5001")))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("relay.batchSize");
        assertThat(violations(bind("elioo.messaging.relay.batch-size", "0"))).hasSize(1);
    }

    @Test
    @DisplayName("the outbox table must be <schema>.outbox_event")
    void outboxTableMustNameOutboxEvent() {
        assertThat(violations(bind("elioo.messaging.outbox-table", "meds.events")))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("outboxTable");
        assertThat(violations(bind("elioo.messaging.outbox-table", "outbox_event"))).hasSize(1);
        assertThat(violations(bind("elioo.messaging.outbox-table", "meds.outbox_event; drop table x"))).hasSize(1);
    }

    @Test
    @DisplayName("a relay interval under 50 ms is refused, and republishing is a non-blank topic")
    void intervalUnder50msRefused() {
        assertThatThrownBy(() -> bind("elioo.messaging.relay.interval", "10ms"))
                .isInstanceOf(BindException.class)
                .rootCause()
                .hasMessageContaining("elioo.messaging.relay.interval");
        assertThat(bind("elioo.messaging.republish", " ").republishing()).isFalse();
        assertThat(bind("elioo.messaging.republish", "patient.patient.v1").republishing()).isTrue();
    }
}
