package com.elioo.appointment.core.tenancy;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaOperations;

import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes one schema's {@link MigrationResult} on {@code platform.tenant-migration.v1} (P51, R7), where the registry
 * waits for every context's result before it marks a tenant active (or suspends it on a failure). The record's key is
 * {@code <slug>:<service>}, its {@code tenant-id} header the slug, its value {@link MigrationResult#toEventJson}. A report
 * counts once the broker acknowledged it: each try waits 5 s for the ack, and three tries 1 s apart fail the report with
 * {@link ReportFailedException}. A try that timed out may still land, so a result can be published twice; the registry
 * reads the newest result per key.
 */
public final class TenantMigrationReporter {

    /** The Kafka header that carries the tenant's slug. */
    public static final String TENANT_HEADER = "tenant-id";

    private static final int TRIES = 3;
    private static final long ACK_SECONDS = 5;
    private static final long PAUSE_MILLIS = 1000;

    private final KafkaOperations<String, String> kafka;
    private final JsonMapper mapper;
    private final String topic;

    /**
     * A report that did not reach the broker in three tries (a migration's result, or a command's answer,
     * {@link TenantCommandListener}); the cause is the last try's failure, never logged by message.
     */
    public static final class ReportFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ReportFailedException(Throwable cause) {
            super("The result could not be reported", cause);
        }
    }

    /**
     * @param kafka  sends the record and acknowledges it
     * @param mapper writes the value
     * @param topic  {@code platform.tenant-migration.v1} ({@code elioo.tenancy.migration-topic})
     */
    public TenantMigrationReporter(KafkaOperations<String, String> kafka, JsonMapper mapper, String topic) {
        this.kafka = Objects.requireNonNull(kafka, "kafka");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.topic = Objects.requireNonNull(topic, "topic");
    }

    /**
     * Sends the result and waits for the broker's ack.
     *
     * @throws ReportFailedException three tries failed, or the thread was interrupted (its flag is set again)
     */
    public void report(MigrationResult result) {
        publish(kafka, topic, result.tenantId(), result.service(), result.toEventJson(mapper));
    }

    /**
     * Publishes one tenant's value on {@code topic}, keyed {@code <slug>:<service>} with the {@code tenant-id} header, and
     * waits for the broker's ack: three tries, each waiting 5 s, 1 s apart. The command results go out the same way.
     *
     * @throws ReportFailedException three tries failed, or the thread was interrupted (its flag is set again)
     */
    static void publish(KafkaOperations<String, String> kafka, String topic, String tenantId, String service,
            String value) {
        Throwable last = null;
        for (int attempt = 1; attempt <= TRIES; attempt++) {
            if (attempt > 1) {
                pause(last);
            }
            ProducerRecord<String, String> record = new ProducerRecord<>(topic, tenantId + ":" + service, value);
            record.headers().add(TENANT_HEADER, tenantId.getBytes(StandardCharsets.UTF_8));
            try {
                kafka.send(record).get(ACK_SECONDS, TimeUnit.SECONDS);
                return;
            } catch (ExecutionException e) {
                last = e.getCause() == null ? e : e.getCause();
            } catch (TimeoutException | RuntimeException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ReportFailedException(e);
            }
        }
        throw new ReportFailedException(last);
    }

    private static void pause(Throwable last) {
        try {
            Thread.sleep(PAUSE_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReportFailedException(last);
        }
    }
}
