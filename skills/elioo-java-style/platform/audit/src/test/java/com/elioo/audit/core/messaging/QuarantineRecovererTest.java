package com.elioo.audit.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@DisplayName("QuarantineRecoverer")
class QuarantineRecovererTest {

    private final Quarantine quarantine = mock(Quarantine.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final QuarantineRecoverer recoverer = new QuarantineRecoverer(quarantine, registry);
    private final ConsumerRecord<String, String> record = new ConsumerRecord<>("appointment.audit.v1", 1, 9L, "k", "v");

    @Test
    @DisplayName("a poison record is stored with the listener's own failure, not Spring's wrapper, and counted by topic")
    void poisonRecordIsQuarantinedAndCounted() {
        IllegalArgumentException poison = new IllegalArgumentException("bad json");
        when(quarantine.store(record, poison)).thenReturn(true);

        recoverer.accept(record, new ListenerExecutionFailedException("wrapper", poison));

        verify(quarantine).store(record, poison);
        assertThat(registry.get(QuarantineRecoverer.QUARANTINED).tag("topic", "appointment.audit.v1").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a record the quarantine refuses on purpose (its tenant was removed) is not counted as quarantined")
    void refusedRecordIsNotCounted() {
        IllegalArgumentException poison = new IllegalArgumentException("bad json");
        when(quarantine.store(record, poison)).thenReturn(false);

        recoverer.accept(record, poison);

        verify(quarantine).store(record, poison);
        assertThat(registry.find(QuarantineRecoverer.QUARANTINED).counter()).as("nothing counted").isNull();
    }

    @Test
    @DisplayName("a failure on an unavailable database is refused: it is retried in place, never put aside")
    void transientFailureIsNeverQuarantined() {
        assertThatThrownBy(() -> recoverer.accept(record, new QueryTimeoutException("database down")))
                .isInstanceOf(IllegalStateException.class);

        verify(quarantine, never()).store(any(), any());
    }

    @Test
    @DisplayName("a quarantine that cannot store the record fails the recovery, so the record is tried again")
    void failedQuarantineFailsTheRecovery() {
        doThrow(new IllegalStateException("insert failed")).when(quarantine).store(any(), any());

        assertThatThrownBy(() -> recoverer.accept(record, new DataIntegrityViolationException("constraint")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(registry.find(QuarantineRecoverer.QUARANTINED).counter()).as("nothing counted").isNull();
    }
}
