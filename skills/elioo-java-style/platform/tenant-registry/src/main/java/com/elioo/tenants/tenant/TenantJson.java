package com.elioo.tenants.tenant;

import java.util.Map;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The value of {@code platform.tenant.v1} (R1): the contract's JSON itself, in the contract's field order, not wrapped
 * in an envelope. Only what the consumers need: the first admin, the API client's settings and the status reason stay
 * in the registry (the event's schema allows no other field).
 */
public final class TenantJson {

    private static final String DEFAULT_PLAN = "standard";

    private TenantJson() {
    }

    /** The tenant's record as the contract has it. */
    public static String event(Tenant tenant, JsonMapper mapper) {
        ObjectNode event = mapper.createObjectNode();
        event.put("id", tenant.id());
        event.put("name", tenant.name());
        ArrayNode modes = event.putArray("modes");
        tenant.modes().forEach(mode -> modes.add(mode.json()));
        ObjectNode identity = event.putObject("identity");
        putOrNull(identity, "realm", tenant.identity().realm());
        putOrNull(identity, "organizationId", tenant.identity().organizationId());
        ArrayNode clientIds = identity.putArray("clientIds");
        tenant.identity().clientIds().forEach(clientIds::add);
        ArrayNode hosts = event.putArray("hosts");
        tenant.hosts().forEach(hosts::add);
        ObjectNode placements = event.putObject("placements");
        for (Map.Entry<String, Placement> placement : tenant.placements().entrySet()) {
            ObjectNode one = placements.putObject(placement.getKey());
            one.put("database", placement.getValue().database());
            one.put("schema", placement.getValue().schema());
        }
        event.put("status", tenant.status().json());
        event.put("plan", tenant.plan() == null ? DEFAULT_PLAN : tenant.plan());
        ObjectNode offboarding = event.putObject("offboarding");
        offboarding.put("exportRequired", tenant.offboarding().exportRequired());
        offboarding.put("graceDays", tenant.offboarding().graceDays());
        offboarding.put("dataRetentionDays", tenant.offboarding().dataRetentionDays());
        offboarding.put("auditRetention", tenant.offboarding().auditRetention().json());
        event.putObject("limits").put("requestsPerSecond", tenant.limits().requestsPerSecond());
        event.put("updatedAt", tenant.updatedAt().toString());
        return mapper.writeValueAsString(event);
    }

    private static void putOrNull(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }
}
