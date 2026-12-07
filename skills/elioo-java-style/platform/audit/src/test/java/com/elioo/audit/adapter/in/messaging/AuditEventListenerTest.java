package com.elioo.audit.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.audit.core.messaging.TransientFailures;
import com.elioo.audit.ingest.AuditRecordReader;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.ingest.InvalidAuditRecordException;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.AuditEventStore.Outcome;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** A record is stored on its own service's topic only (GUIDE §17): one naming another service is quarantined. */
@DisplayName("AuditEventListener")
class AuditEventListenerTest {

    private static final String TOPIC = "appointment.audit.v1";

    private final AuditEventStore store = mock(AuditEventStore.class);
    private final AuditEventListener listener = new AuditEventListener(List.of(TOPIC), new AuditRecordReader(), store,
            new SimpleMeterRegistry());

    private static ConsumerRecord<byte[], byte[]> record(String topic, String service) {
        byte[] value = """
                {"auditId": "%s", "service": "%s", "serviceVersion": "1.4.0", "entityType": "Booking",
                 "entityId": "%s", "subjectId": null, "action": "UPDATED", "actor": "user-7", "actorType": "USER",
                 "actorRoles": ["patient"], "occurredAt": "2026-12-06T09:00:00Z", "traceId": null,
                 "clientRequestId": null, "purpose": null, "changes": {}}"""
                .formatted(UUID.randomUUID(), service, UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        return new ConsumerRecord<>(topic, 2, 41, "Booking:1".getBytes(StandardCharsets.UTF_8), value);
    }

    @Test
    @DisplayName("an event on its own service's topic is appended to <topic>:<partition>")
    void ownTopicIsStored() {
        when(store.append(eq(TOPIC + ":2"), any(IncomingAuditEvent.class))).thenReturn(Outcome.STORED);

        listener.onRecord(record(TOPIC, "appointment"));

        verify(store).append(eq(TOPIC + ":2"), any(IncomingAuditEvent.class));
    }

    @Test
    @DisplayName("an event naming another service than its topic's is refused as poison, never stored: it is quarantined")
    void otherServiceOnTheTopicIsRefused() {
        assertThatThrownBy(() -> listener.onRecord(record(TOPIC, "billing")))
                .isInstanceOfSatisfying(InvalidAuditRecordException.class, refused -> {
                    assertThat(refused).hasMessageNotContaining("billing");
                    assertThat(TransientFailures.isTransient(refused)).isFalse();
                });
        verifyNoInteractions(store);
    }
}
