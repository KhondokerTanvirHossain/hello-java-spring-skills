package {{root}}.{{feature}}.adapter.in.messaging;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import {{root}}.core.messaging.ChangeType;
import {{root}}.core.messaging.CloudEventHeaders;
import {{root}}.core.messaging.EventEnvelope;
import {{root}}.core.messaging.InvalidEventException;
import {{root}}.{{feature}}.adapter.in.messaging.dto.{{Source}}ChangedV1;
import {{root}}.{{feature}}.application.port.in.Apply{{Source}}ChangeUseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Apply{{Source}}ChangeRequestDto;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps this service's copy of {@value #TOPIC} (GUIDE §16, accepted: P50). One record at a time per
 * partition, on the container's thread: a plain {@code void} method that blocks on the use case
 * until its write has committed, so the offset is committed only after it. This class, a listener of
 * {@code adapter/in/messaging}, is the one place a reactive service calls {@code block()}; a
 * {@code Mono}-returning listener would apply a partition's records concurrently.
 *
 * <p>A tombstone (null value) removes a copy marked deleted. Anything else is read with
 * {@link EventEnvelope#read} and Boot's {@code JsonMapper}, which ignores a field this service does
 * not declare. A record that cannot be read ({@link InvalidEventException}) or that the rule refuses
 * goes to the dead-letter topic after its attempts; a database that is down pauses the partition
 * (the kit's error handler).
 *
 * <p>Each record is logged once at DEBUG by its ids (topic, partition, offset, key, event id), never
 * its value (spec §5.5).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Source}}ChangeListener {

    /** The owner's data topic this service copies. */
    public static final String TOPIC = "{{sourceTopic}}";

    private final Apply{{Source}}ChangeUseCase apply{{Source}}ChangeUseCase;
    private final JsonMapper jsonMapper;

    @KafkaListener(topics = TOPIC)
    public void on(ConsumerRecord<String, String> record) {
        log.debug("{{Source}} change received: topic={}, partition={}, offset={}, key={}, eventId={}",
                record.topic(), record.partition(), record.offset(), record.key(), eventIdOf(record));
        UUID id = idOf(record);
        if (record.value() == null) {
            apply{{Source}}ChangeUseCase.removeTombstoned(id).block();
            return;
        }
        EventEnvelope<{{Source}}ChangedV1> event = EventEnvelope.read(jsonMapper, record.value(), {{Source}}ChangedV1.class);
        if (!event.id().equals(id)) {
            throw new InvalidEventException("id is not the record key");
        }
        apply{{Source}}ChangeUseCase.apply(toRequest(event)).block();
    }

    private static Apply{{Source}}ChangeRequestDto toRequest(EventEnvelope<{{Source}}ChangedV1> event) {
        boolean deleted = ChangeType.DELETED.value().equals(event.change());
        {{Source}}ChangedV1 data = event.data();
        return new Apply{{Source}}ChangeRequestDto(event.id(), event.version(), deleted,
                deleted ? null : data.{{ownerCamel}}Id(),
                deleted ? null : data.type());
    }

    /** The record key, the {{Source}}'s id. */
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
