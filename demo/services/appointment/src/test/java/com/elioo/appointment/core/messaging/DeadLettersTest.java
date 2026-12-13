package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.TaskScheduler;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The error handler's decisions (spec §5.4) on a record's failed attempts, as the container hands
 * them over: a poison record is dead-lettered at its third attempt, an outage is retried without
 * limit, and a record whose failures change kind gets the back-off of the new kind.
 */
@DisplayName("DeadLetters")
class DeadLettersTest {

    private static final String TOPIC = "patient.patient.v1";
    private static final String DEAD_LETTER_TOPIC = "reporting.dlt.patient.patient.v1";
    private static final int PARTITION = 4;
    private static final long OFFSET = 17;

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final MessageListenerContainer container = mock(MessageListenerContainer.class);
    @SuppressWarnings("unchecked")
    private final Consumer<String, String> consumer = mock(Consumer.class);
    @SuppressWarnings("unchecked")
    private final KafkaOperations<String, String> template = mock(KafkaOperations.class);
    private DefaultErrorHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(consumer.partitionsFor(eq(DEAD_LETTER_TOPIC), any(Duration.class))).thenReturn(IntStream.range(0, 6)
                .mapToObj(partition -> new PartitionInfo(DEAD_LETTER_TOPIC, partition, null, null, null))
                .toList());
        when(template.send(any(ProducerRecord.class))).thenAnswer(invocation -> CompletableFuture.completedFuture(
                new SendResult<>(invocation.<ProducerRecord<String, String>>getArgument(0), null)));
        handler = DeadLetters.errorHandler(template, "reporting",
                new ListenerContainerPauseService(null, mock(TaskScheduler.class)), registry);
    }

    /**
     * One failed attempt at the record, as the container reports it.
     *
     * @return true when the handler is done with the record (dead-lettered), false when it is retried
     */
    private boolean attempt(Exception failure) {
        ConsumerRecord<?, ?> record = new ConsumerRecord<>(TOPIC, PARTITION, OFFSET, "key", "value");
        try {
            handler.handleRemaining(new ListenerExecutionFailedException("Listener failed", "reporting", failure),
                    List.of(record), consumer, container);
            return true;
        } catch (RuntimeException inRetry) {
            assertThat(inRetry).hasMessageContaining("not yet recovered");
            return false;
        }
    }

    private double retries(String kind) {
        return registry.get(DeadLetters.RETRIES).tag("kind", kind).counter().count();
    }

    @SuppressWarnings("unchecked")
    private ProducerRecord<String, String> deadLetter() {
        ArgumentCaptor<ProducerRecord<String, String>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(sent.capture());
        return sent.getValue();
    }

    @Test
    @DisplayName("a poison record is retried twice, then dead-lettered on its partition with its own error class")
    void poisonIsDeadLetteredAtTheThirdAttempt() {
        InvalidEventException poison = new InvalidEventException("version is missing or below 1");

        assertThat(attempt(poison)).isFalse();
        assertThat(attempt(poison)).isFalse();
        assertThat(attempt(poison)).isTrue();

        ProducerRecord<String, String> letter = deadLetter();
        assertThat(letter.topic()).isEqualTo(DEAD_LETTER_TOPIC);
        assertThat(letter.partition()).isEqualTo(PARTITION);
        assertThat(new String(letter.headers().lastHeader("kafka_dlt-exception-fqcn").value()))
                .isEqualTo(InvalidEventException.class.getName());
        assertThat(letter.headers().lastHeader("kafka_dlt-exception-message")).isNull();
        assertThat(letter.headers().lastHeader("kafka_dlt-exception-stacktrace")).isNull();
        assertThat(retries("poison")).isEqualTo(2);
        assertThat(registry.get(DeadLetters.DEAD_LETTERS).tag("topic", TOPIC).counter().count()).isEqualTo(1);
        verify(container, times(2)).pause();
    }

    @Test
    @DisplayName("a record without a tenant (P51) is dead-lettered at its first attempt, with no retry and no pause")
    void missingTenantIsDeadLetteredAtOnce() {
        assertThat(attempt(new MissingTenantException())).isTrue();

        ProducerRecord<String, String> letter = deadLetter();
        assertThat(letter.topic()).isEqualTo(DEAD_LETTER_TOPIC);
        assertThat(new String(letter.headers().lastHeader("kafka_dlt-exception-fqcn").value()))
                .isEqualTo(MissingTenantException.class.getName());
        assertThat(retries("poison")).isZero();
        verify(container, never()).pause();
    }

    @Test
    @DisplayName("an outage is retried without limit, pausing the container each time, never dead-lettered")
    void outageIsRetriedWithoutLimit() {
        for (int i = 0; i < 20; i++) {
            assertThat(attempt(new AppException(ErrorCode.DATABASE_ERROR))).isFalse();
        }

        verify(template, never()).send(any(ProducerRecord.class));
        verify(container, times(20)).pause();
        assertThat(retries("transient")).isEqualTo(20);
    }

    @Test
    @DisplayName("an outage then a conflict (one exception class, two kinds) ends in the dead-letter topic, not in endless retries")
    void outageThenConflictIsDeadLettered() {
        for (int i = 0; i < 5; i++) {
            assertThat(attempt(new AppException(ErrorCode.DATABASE_ERROR))).isFalse();
        }

        // The attempt that changes kind still waits out the outage's back-off; then three as poison.
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isTrue();

        assertThat(new String(deadLetter().headers().lastHeader("kafka_dlt-exception-fqcn").value()))
                .isEqualTo(AppException.class.getName());
    }

    @Test
    @DisplayName("a conflict then an outage at the last attempt is not dead-lettered: it is retried in place")
    void conflictThenOutageIsRetriedInPlace() {
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(attempt(new AppException(ErrorCode.CONFLICT))).isFalse();

        for (int i = 0; i < 10; i++) {
            assertThat(attempt(new AppException(ErrorCode.DATABASE_ERROR))).isFalse();
        }

        verify(template, never()).send(any(ProducerRecord.class));
    }

    @Test
    @DisplayName("the paused-partitions gauge counts every assigned partition of a container paused by the handler")
    void pausedPartitionsCountsThePausedContainersPartitions() {
        assertThat(registry.get(DeadLetters.PAUSED_PARTITIONS).gauge().value()).isZero();
        when(container.getAssignedPartitions()).thenReturn(List.of(
                new TopicPartition(TOPIC, 0), new TopicPartition(TOPIC, 1), new TopicPartition(TOPIC, PARTITION)));

        attempt(new AppException(ErrorCode.DATABASE_ERROR));
        when(container.isPauseRequested()).thenReturn(true);

        assertThat(registry.get(DeadLetters.PAUSED_PARTITIONS).gauge().value()).isEqualTo(3);
        when(container.isPauseRequested()).thenReturn(false);
        assertThat(registry.get(DeadLetters.PAUSED_PARTITIONS).gauge().value()).isZero();
    }

    @Test
    @DisplayName("a consumer name that is not a topic name part is refused when the handler is made")
    void badConsumerNameIsRefused() {
        assertThatThrownBy(() -> DeadLetters.errorHandler(template, "Reporting Service",
                new ListenerContainerPauseService(null, mock(TaskScheduler.class)), registry))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
