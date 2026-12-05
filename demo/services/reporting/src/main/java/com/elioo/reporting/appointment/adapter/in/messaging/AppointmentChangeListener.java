package com.elioo.reporting.appointment.adapter.in.messaging;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.elioo.reporting.appointment.adapter.in.messaging.dto.AppointmentChangedV1;
import com.elioo.reporting.appointment.application.port.in.ApplyAppointmentChangeUseCase;
import com.elioo.reporting.appointment.application.port.in.dto.request.ApplyAppointmentChangeRequestDto;
import com.elioo.reporting.core.messaging.ChangeType;
import com.elioo.reporting.core.messaging.CloudEventHeaders;
import com.elioo.reporting.core.messaging.EventEnvelope;
import com.elioo.reporting.core.messaging.InvalidEventException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps this service's copy of {@value #TOPIC} (GUIDE §16, accepted: P50). One record at a time per
 * partition, on the container's thread: a plain {@code void} method that blocks on the use case
 * until its write has committed, so the offset is committed only after it. This class, a listener of
 * {@code adapter/in/messaging}, is the one place a reactive service calls {@code block()}; a
 * {@code Mono}-returning listener would apply a partition's records concurrently. Its group is
 * {@code spring.application.name}, {@code reporting}.
 *
 * <p>A tombstone (null value) removes a copy marked deleted. Anything else is read with
 * {@link EventEnvelope#read} and Boot's {@code JsonMapper}, which ignores a field this service does
 * not declare. A record that cannot be read ({@link InvalidEventException}) or that the rule refuses
 * goes to {@code reporting.dlt.appointment.appointment.v1} after its attempts; a database that is
 * down pauses the partition (the kit's error handler).
 *
 * <p>Each record is logged once at DEBUG by its ids (topic, partition, offset, key, event id), never
 * its value (spec §5.5).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentChangeListener {

    /** The owner's data topic this service copies. */
    public static final String TOPIC = "appointment.appointment.v1";

    private final ApplyAppointmentChangeUseCase applyAppointmentChangeUseCase;
    private final JsonMapper jsonMapper;

    @KafkaListener(topics = TOPIC)
    public void on(ConsumerRecord<String, String> record) {
        log.debug("Appointment change received: topic={}, partition={}, offset={}, key={}, eventId={}",
                record.topic(), record.partition(), record.offset(), record.key(), eventIdOf(record));
        UUID id = idOf(record);
        if (record.value() == null) {
            applyAppointmentChangeUseCase.removeTombstoned(id).block();
            return;
        }
        EventEnvelope<AppointmentChangedV1> event = EventEnvelope.read(jsonMapper, record.value(), AppointmentChangedV1.class);
        if (!event.id().equals(id)) {
            throw new InvalidEventException("id is not the record key");
        }
        applyAppointmentChangeUseCase.apply(toRequest(event)).block();
    }

    private static ApplyAppointmentChangeRequestDto toRequest(EventEnvelope<AppointmentChangedV1> event) {
        boolean deleted = ChangeType.DELETED.value().equals(event.change());
        AppointmentChangedV1 data = event.data();
        return new ApplyAppointmentChangeRequestDto(event.id(), event.version(), deleted,
                deleted ? null : data.doctorId(),
                deleted ? null : data.patientId(),
                deleted ? null : data.startsAt(),
                deleted ? null : data.status());
    }

    /** The record key, the Appointment's id. */
    private static UUID idOf(ConsumerRecord<String, String> record) {
        if (record.key() == null) {
            throw new InvalidEventException("key is missing");
        }
        try {
            return UUID.fromString(record.key());
        } catch (IllegalArgumentException notUuid) {
            throw new InvalidEventException("key is not a UUID");
        }
    }

    private static String eventIdOf(ConsumerRecord<String, String> record) {
        Header header = record.headers().lastHeader(CloudEventHeaders.ID);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
