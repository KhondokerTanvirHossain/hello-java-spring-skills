package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.chain.CanonicalJson;
import com.elioo.audit.chain.ChainRow;
import com.elioo.audit.core.messaging.TransientFailures;
import com.elioo.audit.store.StreamForkedException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Which ingest failures the listener's error handling retries in place and which it quarantines after
 * 3 attempts (GUIDE §17): a moved stream head is retried (the retry reads the new head); a record that
 * can never be stored is poison, never retried forever.
 */
@DisplayName("Ingest failure kinds")
class IngestFailureKindsTest {

    @Test
    @DisplayName("a stream head that moved during the append is transient: retried in place, never quarantined")
    void streamForkedIsTransient() {
        assertThat(TransientFailures.isTransient(new StreamForkedException("appointment.audit.v1:0"))).isTrue();
    }

    @Test
    @DisplayName("an unreadable record is poison")
    void invalidRecordIsPoison() {
        assertThat(TransientFailures.isTransient(new InvalidAuditRecordException("auditId is missing"))).isFalse();
    }

    @Test
    @DisplayName("a value with no canonical form (a number beyond Postgres numeric, NaN) is poison")
    void noCanonicalFormIsPoison() {
        Throwable beyondNumeric = catchThrowable(() -> CanonicalJson.of(rowWith(
                JsonNodeFactory.instance.numberNode(new BigDecimal("1e999999999")))));
        Throwable notANumber = catchThrowable(() -> CanonicalJson.of(rowWith(
                JsonNodeFactory.instance.numberNode(Double.NaN))));

        assertThat(beyondNumeric).isInstanceOf(IllegalArgumentException.class);
        assertThat(notANumber).isNotNull();
        assertThat(TransientFailures.isTransient(beyondNumeric)).isFalse();
        assertThat(TransientFailures.isTransient(notANumber)).isFalse();
    }

    private static ChainRow rowWith(JsonNode number) {
        return new ChainRow("appointment.audit.v1:0", 1, UUID.randomUUID(), "appointment", "1.4.0", "Booking", null,
                null, "UPDATED", "user-7", "USER", List.of(), Instant.EPOCH, Instant.EPOCH, null, null,
                JsonNodeFactory.instance.objectNode().set("fee", number), null);
    }
}
