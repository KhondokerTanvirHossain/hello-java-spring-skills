package com.elioo.appointment.core.tenancy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One tenant as {@code platform.tenant.v1} carries it (contract, P51). The directory holds these; admission,
 * the tenant transaction and the migrator read them.
 *
 * @param id         the slug, immutable
 * @param name       the display name (the schema requires it; reading stays lenient)
 * @param modes      how this tenant's callers prove it
 * @param identity   the realm, organization and clients that name it
 * @param hosts      the host names the gateway maps to it
 * @param placements per service context: the database alias and schema its data lives in
 * @param status     the lifecycle state
 * @param plan       the plan name
 * @param offboarding what happens to its data when it leaves
 * @param limits     the gateway's per-tenant limits
 * @param updatedAt  when the registry last wrote the record: the newest wins
 */
public record TenantRecord(String id, String name, Set<TenantMode> modes, Identity identity, List<String> hosts,
        Map<String, Placement> placements, TenantStatus status, String plan, Offboarding offboarding,
        Limits limits, Instant updatedAt) {

    /** The names a tenant's tokens carry; {@code realm} and {@code organizationId} are null when the tenant has none. */
    public record Identity(String realm, String organizationId, List<String> clientIds) { }

    /** Where a service context's data lives: the database alias and the schema in it. */
    public record Placement(String database, String schema) { }

    /** The offboarding terms (spec T§5.6). */
    public record Offboarding(boolean exportRequired, int graceDays, int dataRetentionDays, String auditRetention) { }

    /** The gateway's per-tenant rate. */
    public record Limits(int requestsPerSecond) { }

    public TenantRecord {
        modes = Set.copyOf(modes);
        hosts = List.copyOf(hosts);
        placements = Map.copyOf(placements);
    }

    /**
     * Reads one record. A field this version does not know is ignored; a field it needs and cannot read is an
     * {@link InvalidTenantRecordException} that names the field and never its value.
     */
    public static TenantRecord read(JsonMapper mapper, String json) {
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new InvalidTenantRecordException("record");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidTenantRecordException("record");
        }
        return new TenantRecord(
                text(root, "id", true),
                text(root, "name", false),
                modes(root.path("modes")),
                identity(root.path("identity")),
                strings(root.path("hosts"), "hosts"),
                placements(root.path("placements")),
                status(root.path("status")),
                text(root, "plan", false),
                offboarding(root.path("offboarding")),
                limits(root.path("limits")),
                updatedAt(root.path("updatedAt")));
    }

    /** This tenant's placement for a service context, when the registry has placed it. */
    public Optional<Placement> placementFor(String context) {
        return Optional.ofNullable(placements.get(context));
    }

    private static String text(JsonNode parent, String field, boolean required) {
        JsonNode node = parent.path(field);
        if (node.isString() && !node.asString().isBlank()) {
            return node.asString();
        }
        if (required || !(node.isMissingNode() || node.isNull())) {
            throw new InvalidTenantRecordException(field);
        }
        return null;
    }

    private static TenantStatus status(JsonNode node) {
        return TenantStatus.of(node.isString() ? node.asString() : null)
                .orElseThrow(() -> new InvalidTenantRecordException("status"));
    }

    private static Set<TenantMode> modes(JsonNode node) {
        if (!node.isArray() || node.isEmpty()) {
            throw new InvalidTenantRecordException("modes");
        }
        Set<TenantMode> modes = EnumSet.noneOf(TenantMode.class);
        for (JsonNode element : node) {
            try {
                modes.add(TenantMode.of(element.isString() ? element.asString() : null));
            } catch (IllegalArgumentException e) {
                throw new InvalidTenantRecordException("modes");
            }
        }
        return modes;
    }

    private static Identity identity(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return new Identity(null, null, List.of());
        }
        if (!node.isObject()) {
            throw new InvalidTenantRecordException("identity");
        }
        return new Identity(text(node, "realm", false), text(node, "organizationId", false),
                strings(node.path("clientIds"), "identity"));
    }

    private static List<String> strings(JsonNode node, String field) {
        if (node.isMissingNode() || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new InvalidTenantRecordException(field);
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : node) {
            if (!element.isString()) {
                throw new InvalidTenantRecordException(field);
            }
            values.add(element.asString());
        }
        return values;
    }

    private static Map<String, Placement> placements(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new InvalidTenantRecordException("placements");
        }
        Map<String, Placement> placements = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            JsonNode placement = entry.getValue();
            String database = placement.isObject() ? text(placement, "database", false) : null;
            String schema = placement.isObject() ? text(placement, "schema", false) : null;
            if (database == null || schema == null) {
                throw new InvalidTenantRecordException("placements");
            }
            placements.put(entry.getKey(), new Placement(database, schema));
        }
        return placements;
    }

    private static Offboarding offboarding(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new InvalidTenantRecordException("offboarding");
        }
        return new Offboarding(node.path("exportRequired").asBoolean(false), node.path("graceDays").asInt(0),
                node.path("dataRetentionDays").asInt(0), text(node, "auditRetention", false));
    }

    private static Limits limits(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new InvalidTenantRecordException("limits");
        }
        return new Limits(node.path("requestsPerSecond").asInt(0));
    }

    private static Instant updatedAt(JsonNode node) {
        if (!node.isString()) {
            throw new InvalidTenantRecordException("updatedAt");
        }
        try {
            return OffsetDateTime.parse(node.asString()).toInstant();
        } catch (DateTimeParseException e) {
            throw new InvalidTenantRecordException("updatedAt");
        }
    }
}
