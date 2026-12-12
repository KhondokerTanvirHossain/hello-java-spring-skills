package com.elioo.analytics.appointmentsperdoctorday.adapter.in.messaging;

import java.nio.charset.StandardCharsets;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RemoveTenantDataUseCase;
import com.elioo.analytics.core.messaging.CloudEventHeaders;
import com.elioo.analytics.core.messaging.InvalidEventException;
import com.elioo.analytics.core.security.Caller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Removes a tenant's analytics rows when the registry says the tenant is removed (P52, R19, GUIDE §16). It reads
 * {@value #TOPIC}, the platform's tenant directory, in its own group ({@value #GROUP}): the directory source of tenancy
 * reads the same topic with no group, so neither takes the other's offsets. One record at a time per partition, on the
 * container's thread, a plain {@code void} method that blocks on the use case until its transaction has committed, so
 * the offset is committed only after it. This class, a listener of {@code adapter/in/messaging}, is the one place a
 * reactive service calls {@code block()}.
 *
 * <p>{@value #GROUP} is one fixed group for every instance of the service: Kafka hands each record to one member of
 * the group, so one instance handles each removal, in the one analytics database every instance shares. The listener
 * assumes that single group; a group per instance would have every instance delete the same rows (harmless, as the use
 * case is idempotent, but each removal would run once per instance).
 *
 * <p>The value is the tenant record itself, not an event envelope. Only {@code status == "removed"} acts; every other
 * state, and a record with no value, is skipped; a record with no status is invalid. The use case is idempotent: the
 * topic can be read again from its start (a source retry replays it), and a second removal finds nothing to delete. A
 * record that cannot be read ({@link InvalidEventException}) goes to the dead-letter topic after its attempts; a
 * database that is down pauses the partition (the kit's error handler).
 *
 * <p>Each record is logged once at DEBUG by its ids (topic, partition, offset, key, event id), never its value.
 */
@Component
@ConditionalOnProperty("elioo.tenancy.enabled")
@RequiredArgsConstructor
@Slf4j
public class TenantRemovedListener {

    /** The registry's topic of tenant records. */
    public static final String TOPIC = "platform.tenant.v1";

    /** This service's group on it. */
    public static final String GROUP = "analytics-tenant-removal";

    private static final String REMOVED = "removed";

    private final RemoveTenantDataUseCase removeTenantDataUseCase;
    private final JsonMapper jsonMapper;

    @KafkaListener(topics = TOPIC, groupId = GROUP)
    public void on(ConsumerRecord<String, String> record) {
        log.debug("Tenant record received: topic={}, partition={}, offset={}, key={}, eventId={}",
                record.topic(), record.partition(), record.offset(), record.key(), eventIdOf(record));
        if (record.value() == null) {
            return;
        }
        JsonNode tenant = read(record.value());
        String status = text(tenant, "status");
        if (status == null) {
            throw new InvalidEventException("status is missing");
        }
        if (!REMOVED.equals(status)) {
            return;
        }
        String slug = text(tenant, "id");
        if (slug == null || !Caller.TENANT_SLUG.matcher(slug).matches()) {
            throw new InvalidEventException("id is no tenant slug");
        }
        removeTenantDataUseCase.remove(slug).block();
    }

    private JsonNode read(String value) {
        JsonNode root;
        try {
            root = jsonMapper.readTree(value);
        } catch (JacksonException e) {
            throw new InvalidEventException("value is no JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidEventException("value is no JSON object");
        }
        return root;
    }

    private static String text(JsonNode parent, String field) {
        JsonNode node = parent.path(field);
        return node.isString() ? node.asString() : null;
    }

    private static String eventIdOf(ConsumerRecord<String, String> record) {
        Header header = record.headers().lastHeader(CloudEventHeaders.ID);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
