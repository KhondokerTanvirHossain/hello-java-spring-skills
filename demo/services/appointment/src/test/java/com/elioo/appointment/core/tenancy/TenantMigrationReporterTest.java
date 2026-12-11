package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.NetworkException;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.support.SendResult;

import tools.jackson.databind.json.JsonMapper;

/**
 * The migration report on {@code platform.tenant-migration.v1} (P51, R7): key {@code <slug>:<service>}, header
 * {@code tenant-id}, the result's event value; a send is tried three times before the report fails.
 */
@DisplayName("TenantMigrationReporter")
class TenantMigrationReporterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOPIC = "platform.tenant-migration.v1";
    private static final MigrationResult RESULT = new MigrationResult("north-clinic", "meds", "meds",
            MigrationResult.Status.SUCCEEDED, null, Instant.parse("2026-12-08T09:31:00Z"), "shared-1", 3, 42);

    @SuppressWarnings("unchecked")
    private final KafkaOperations<String, String> kafka = mock(KafkaOperations.class);
    private final TenantMigrationReporter reporter = new TenantMigrationReporter(kafka, JSON, TOPIC);

    private static CompletableFuture<SendResult<String, String>> acknowledged() {
        return CompletableFuture.completedFuture(null);
    }

    private static CompletableFuture<SendResult<String, String>> refused() {
        return CompletableFuture.failedFuture(new NetworkException("broker unreachable"));
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<ProducerRecord<String, String>> sent() {
        return ArgumentCaptor.forClass(ProducerRecord.class);
    }

    @Test
    @DisplayName("sends the result's event value, keyed <slug>:<service>, with the tenant-id header")
    void sendsTheEventKeyedBySlugAndService() {
        when(kafka.send(any(ProducerRecord.class))).thenReturn(acknowledged());

        reporter.report(RESULT);

        ArgumentCaptor<ProducerRecord<String, String>> record = sent();
        verify(kafka).send(record.capture());
        assertThat(record.getValue().topic()).isEqualTo(TOPIC);
        assertThat(record.getValue().key()).isEqualTo("north-clinic:meds");
        assertThat(record.getValue().value()).isEqualTo(RESULT.toEventJson(JSON));
        Header header = record.getValue().headers().lastHeader("tenant-id");
        assertThat(header).isNotNull();
        assertThat(new String(header.value(), StandardCharsets.UTF_8)).isEqualTo("north-clinic");
    }

    @Test
    @DisplayName("a send that fails is tried again; the second ack ends the report")
    void triesAgainAfterAFailedSend() {
        when(kafka.send(any(ProducerRecord.class))).thenReturn(refused(), acknowledged());

        reporter.report(RESULT);

        verify(kafka, times(2)).send(any(ProducerRecord.class));
    }

    @Test
    @DisplayName("three failed tries fail the report with ReportFailedException, the message holding no value")
    void threeFailedTriesFailTheReport() {
        when(kafka.send(any(ProducerRecord.class))).thenReturn(refused());

        Throwable thrown = catchThrowable(() -> reporter.report(RESULT));

        assertThat(thrown).isInstanceOf(TenantMigrationReporter.ReportFailedException.class)
                .hasMessageNotContaining("north-clinic").hasMessageNotContaining("broker unreachable");
        verify(kafka, times(3)).send(any(ProducerRecord.class));
    }
}
