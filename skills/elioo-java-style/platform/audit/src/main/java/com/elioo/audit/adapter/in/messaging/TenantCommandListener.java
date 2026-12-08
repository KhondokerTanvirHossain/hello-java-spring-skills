package com.elioo.audit.adapter.in.messaging;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

import com.elioo.audit.tenant.ExportExistsException;
import com.elioo.audit.tenant.TenantCommandResults;
import com.elioo.audit.tenant.TenantExport;
import com.elioo.audit.tenant.TenantRemoval;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The registry's commands (T§5.7, R4), read from {@code platform.tenant-command.v1} one at a time, in the group
 * {@code audit-tenant-commands}; only when {@code elioo.audit.tenancy.enabled} (no bean otherwise: the topic is
 * never read). The Kafka ACL vouches that only the registry writes the topic.
 *
 * <ul>
 *   <li>{@code remove-audit}: {@link TenantRemoval}, then a {@code succeeded} result, or a {@code failed} one naming the
 *       failure's class. A repeat succeeds again.</li>
 *   <li>{@code export}: {@link TenantExport}, then a {@code succeeded} result with the zip's location, SHA-256 and
 *       size, or a {@code failed} one: {@code exists} when the command's object is there already (a command is never
 *       exported twice into the same place), else the failure's class. Any other kind is ignored with a DEBUG line:
 *       a service ignores a kind it does not handle.</li>
 *   <li>a value that is no command (not JSON, a missing field, a slug or id that is not one) is logged as one WARN
 *       with its topic, partition and offset, and skipped: the registry's attempt times out.</li>
 * </ul>
 */
@Slf4j
public class TenantCommandListener {

    /** The command topic. */
    public static final String TOPIC = "platform.tenant-command.v1";
    static final String REMOVE_AUDIT = "remove-audit";
    static final String EXPORT = "export";
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");

    private final JsonMapper mapper;
    private final TenantRemoval removal;
    private final TenantExport export;
    private final TenantCommandResults results;

    public TenantCommandListener(JsonMapper mapper, TenantRemoval removal, TenantExport export,
            TenantCommandResults results) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.removal = Objects.requireNonNull(removal, "removal");
        this.export = Objects.requireNonNull(export, "export");
        this.results = Objects.requireNonNull(results, "results");
    }

    // Strings, whatever the service's raw-bytes default: the command is the registry's JSON.
    @KafkaListener(topics = TOPIC, groupId = "audit-tenant-commands", properties = {
        "key.deserializer=org.apache.kafka.common.serialization.StringDeserializer",
        "value.deserializer=org.apache.kafka.common.serialization.StringDeserializer"})
    public void onCommand(ConsumerRecord<String, String> record) {
        JsonNode command = parse(record.value());
        if (command == null) {
            log.warn("Tenant command skipped as unreadable: topic={} partition={} offset={}", record.topic(),
                    record.partition(), record.offset());
            return;
        }
        String kind = command.get("kind").stringValue();
        if (!REMOVE_AUDIT.equals(kind) && !EXPORT.equals(kind)) {
            log.debug("Tenant command ignored: kind={} offset={}", kind, record.offset());
            return;
        }
        UUID commandId = UUID.fromString(command.get("commandId").stringValue());
        String tenantId = command.get("tenantId").stringValue();
        if (EXPORT.equals(kind)) {
            export(commandId, tenantId);
            return;
        }
        try {
            removal.remove(tenantId, commandId);
        } catch (RuntimeException e) {
            log.error("Tenant streams not removed: tenant={} commandId={} error={}", tenantId, commandId,
                    e.getClass().getName());
            results.failed(commandId, tenantId, REMOVE_AUDIT, e.getClass());
            return;
        }
        results.succeeded(commandId, tenantId, REMOVE_AUDIT);
    }

    private void export(UUID commandId, String tenantId) {
        TenantExport.ExportedFile file;
        try {
            file = export.export(tenantId, commandId);
        } catch (ExportExistsException e) {
            log.warn("Tenant not exported, the object exists: tenant={} commandId={}", tenantId, commandId);
            results.failed(commandId, tenantId, EXPORT, "exists");
            return;
        } catch (RuntimeException e) {
            log.error("Tenant not exported: tenant={} commandId={} error={}", tenantId, commandId, e.getClass().getName());
            results.failed(commandId, tenantId, EXPORT, e.getClass());
            return;
        }
        results.exported(commandId, tenantId, file);
    }

    /** The command when the value is one (commandId, tenantId, kind and at, as the schema has them); else null. */
    private JsonNode parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(value);
            if (!node.isObject() || !text(node, "kind") || !text(node, "at")
                    || !text(node, "tenantId") || !SLUG.matcher(node.get("tenantId").stringValue()).matches()
                    || !text(node, "commandId")) {
                return null;
            }
            UUID.fromString(node.get("commandId").stringValue());
            return node;
        } catch (JacksonException | IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean text(JsonNode node, String field) {
        return node.hasNonNull(field) && node.get(field).isString();
    }
}
