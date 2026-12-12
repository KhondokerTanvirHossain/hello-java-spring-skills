package com.elioo.audit.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;

import com.elioo.audit.core.util.exception.AppException;
import com.elioo.audit.core.validation.ErrorCode;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The error handler's decisions on a record's failed attempts, as the container hands them over (the
 * messaging kit's DeadLettersTest, with the dead-letter topic replaced by the quarantine): a poison
 * record is quarantined at its third attempt, an outage is retried without limit and never
 * quarantined, a record whose failures change kind gets the back-off of the new kind, and a
 * quarantine that cannot store the record leaves it to be retried.
 */
@DisplayName("ListenerErrors")
class ListenerErrorsTest {

    private static final String TOPIC = "appointment.audit.v1";
    private static final int PARTITION = 4;
    private static final long OFFSET = 17;

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final MessageListenerContainer container = mock(MessageListenerContainer.class);
    @SuppressWarnings("unchecked")
    private final Consumer<String, String> consumer = mock(Consumer.class);
    private final Quarantine quarantine = mock(Quarantine.class);
    private DefaultErrorHandler handler;

    @BeforeEach
    void setUp() {
        when(quarantine.store(any(), any())).thenReturn(true);
        handler = ListenerErrors.errorHandler(quarantine,
                new ListenerContainerPauseService(null, mock(TaskScheduler.class)), registry);
    }

    /**
     * One failed attempt at the record, as the container reports it.
     *
     * @return true when the handler is done with the record (quarantined), false when it is retried
     */
    private boolean attempt(Exception failure) {
        ConsumerRecord<?, ?> record = new ConsumerRecord<>(TOPIC, PARTITION, OFFSET, "key", "value");
        try {
            handler.handleRemaining(new ListenerExecutionFailedException("Listener failed", "audit", failure),
                    List.of(record), consumer, container);
            return true;
        } catch (RuntimeException inRetry) {
            assertThat(inRetry).hasMessageContaining("not yet recovered");
            return false;
        }
    }

    private double retries(String kind) {
        return registry.get(ListenerErrors.RETRIES).tag("kind", kind).counter().count();
    }

    @Test
    @DisplayName("a poison record is retried twice, then quarantined with its own failure and counted")
    void poisonIsQuarantinedAtTheThirdAttempt() {
        IllegalArgumentException poison = new IllegalArgumentException("not json");

        assertThat(attempt(poison)).isFalse();
        assertThat(attempt(poison)).isFalse();
        assertThat(attempt(poison)).isTrue();

        ArgumentCaptor<ConsumerRecord<?, ?>> stored = ArgumentCaptor.forClass(ConsumerRecord.class);
        verify(quarantine).store(stored.capture(), any());
        assertThat(stored.getValue().topic()).isEqualTo(TOPIC);
        assertThat(stored.getValue().partition()).isEqualTo(PARTITION);
        assertThat(stored.getValue().offset()).isEqualTo(OFFSET);
        verify(quarantine).store(any(), org.mockito.ArgumentMatchers.same(poison));
        assertThat(retries("poison")).isEqualTo(2);
        assertThat(registry.get(QuarantineRecoverer.QUARANTINED).tag("topic", TOPIC).counter().count()).isEqualTo(1);
        verify(container, times(2)).pause();
    }

    @Test
    @DisplayName("an outage is retried without limit, pausing the container each time, never quarantined")
    void outageIsRetriedWithoutLimit() {
        for (int i = 0; i < 20; i++) {
            assertThat(attempt(new AppException(ErrorCode.DATABASE_ERROR))).isFalse();
        }

        verify(quarantine, never()).store(any(), any());
        verify(container, times(20)).pause();
        assertThat(retries("transient")).isEqualTo(20);
    }

    @Test
    @DisplayName("an outage then a conflict (one exception class, two kinds) ends in the quarantine, not in endless retries")
    void outageThenConflictIsQuarantined() {
        for (int i = 0; i < 5; i++) {
            assertThat(attempt(new AppException(ErrorCode.DATABASE_ERROR))).isFalse();
        }

        // The attempt that changes kind still waits out the outage's back-off; then three as poison.
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isTrue();

        verify(quarantine).store(any(), any());
    }

    @Test
    @DisplayName("a conflict then an outage at the last attempt is not quarantined: it is retried in place")
    void conflictThenOutageIsRetriedInPlace() {
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();

        for (int i = 0; i < 10; i++) {
            assertThat(attempt(new AppException(ErrorCode.DATABASE_ERROR))).isFalse();
        }

        verify(quarantine, never()).store(any(), any());
    }

    @Test
    @DisplayName("a quarantine that cannot store the record leaves it unrecovered: it is retried, and nothing is counted")
    void failedQuarantineRetriesTheRecord() {
        doThrow(new IllegalStateException("insert failed")).when(quarantine).store(any(), any());
        IllegalArgumentException poison = new IllegalArgumentException("not json");

        assertThat(attempt(poison)).isFalse();
        assertThat(attempt(poison)).isFalse();
        // The third attempt reaches the recoverer, which fails: the container sees an error, not "recovered".
        boolean done;
        try {
            done = attempt(poison);
        } catch (AssertionError | RuntimeException e) {
            done = false;
        }

        assertThat(done).isFalse();
        verify(quarantine).store(any(), any());
        assertThat(registry.find(QuarantineRecoverer.QUARANTINED).counter()).isNull();
    }

    @Test
    @DisplayName("the paused-partitions gauge counts every assigned partition of a container paused by the handler")
    void pausedPartitionsCountsThePausedContainersPartitions() {
        assertThat(registry.get(ListenerErrors.PAUSED_PARTITIONS).gauge().value()).isZero();
        when(container.getAssignedPartitions()).thenReturn(List.of(
                new TopicPartition(TOPIC, 0), new TopicPartition(TOPIC, 1), new TopicPartition(TOPIC, PARTITION)));

        attempt(new AppException(ErrorCode.DATABASE_ERROR));
        when(container.isPauseRequested()).thenReturn(true);

        assertThat(registry.get(ListenerErrors.PAUSED_PARTITIONS).gauge().value()).isEqualTo(3);
        when(container.isPauseRequested()).thenReturn(false);
        assertThat(registry.get(ListenerErrors.PAUSED_PARTITIONS).gauge().value()).isZero();
    }

    @Test
    @DisplayName("a log line shows a key as its length and a short SHA-256, never its bytes: untrusted input stays out")
    void keyLoggedAsLengthAndHashPrefix() {
        byte[] key = "Booking:\u001b[31mforged\nline".getBytes(StandardCharsets.UTF_8);
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>(TOPIC, PARTITION, OFFSET, key, new byte[0]);

        String shown = ListenerErrors.keyOf(record);

        assertThat(shown).matches(key.length + " bytes sha256:[0-9a-f]{12}").doesNotContain("forged");
        assertThat(ListenerErrors.keyOf(new ConsumerRecord<>(TOPIC, PARTITION, OFFSET, null, new byte[0])))
                .isEqualTo("null");
    }

    @Test
    @DisplayName("a log line shows ce_id at most 128 characters, with control characters replaced")
    void eventIdCappedAndEscaped() {
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>(TOPIC, PARTITION, OFFSET, null, new byte[0]);
        record.headers().add(new RecordHeader("ce_id",
                ("id\r\nforged-line\u0000" + "x".repeat(300)).getBytes(StandardCharsets.UTF_8)));

        String shown = ListenerErrors.eventIdOf(record);

        assertThat(shown).hasSize(128).startsWith("id??forged-line?xxx").doesNotContainPattern("\\p{Cntrl}");
    }
}
