package com.elioo.tenants.messaging;

import java.time.Instant;
import java.util.UUID;

/**
 * A command the registry sends to every service on {@code platform.tenant-command.v1} (R4): key slug, value this record as JSON.
 *
 * @param commandId a UUIDv7; each attempt of a step sends a new one
 * @param tenantId  the tenant the command is about
 * @param kind      {@code export} or {@code remove-audit}
 * @param at        when the registry made it
 */
public record TenantCommand(UUID commandId, String tenantId, String kind, Instant at) {

    public static final String TOPIC = "platform.tenant-command.v1";
    public static final String EXPORT = "export";
    public static final String REMOVE_AUDIT = "remove-audit";
}
