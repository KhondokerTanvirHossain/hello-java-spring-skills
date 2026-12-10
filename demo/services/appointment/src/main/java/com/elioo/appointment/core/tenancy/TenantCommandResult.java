package com.elioo.appointment.core.tenancy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.json.JsonMapper;

/**
 * One service's answer to a command of {@code platform.tenant-command.v1} (P51, R21; plan 2 R4), published on
 * {@code platform.tenant-command-result.v1}. A succeeded export carries where the zip is, its SHA-256 (hex) and its size;
 * a failure is named by the exception's simple class name, never its message (D17).
 *
 * @param commandId the command's id
 * @param tenantId  the tenant's slug
 * @param kind      the command's kind ({@code export})
 * @param service   the service that answers ({@code spring.application.name})
 * @param context   the service's context ({@code elioo.tenancy.context})
 * @param status    whether the command was carried out
 * @param location  the export's location; null when it failed
 * @param sha256    the zip's SHA-256, hex; null when it failed
 * @param bytes     the zip's size; null when it failed
 * @param error     the failure's class name; null when it succeeded
 * @param at        when the answer was made
 */
public record TenantCommandResult(UUID commandId, String tenantId, String kind, String service, String context,
        Status status, String location, String sha256, Long bytes, String error, Instant at) {

    /** The result's status; its JSON form is lower case. */
    public enum Status {
        SUCCEEDED, FAILED;

        /** {@code succeeded} or {@code failed}. */
        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** An export that was written. */
    public static TenantCommandResult exported(UUID commandId, String tenantId, String service, String context,
            TenantExporter.Exported exported, Instant at) {
        return new TenantCommandResult(commandId, tenantId, "export", service, context, Status.SUCCEEDED,
                exported.location(), exported.sha256(), exported.bytes(), null, at);
    }

    /** A command that failed, named by the error's class. */
    public static TenantCommandResult failed(UUID commandId, String tenantId, String kind, String service, String context,
            String error, Instant at) {
        return new TenantCommandResult(commandId, tenantId, kind, service, context, Status.FAILED, null, null, null, error,
                at);
    }

    /** The {@code platform.tenant-command-result.v1} value: exactly the contract's eleven fields, nulls included. */
    public String toEventJson(JsonMapper mapper) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("commandId", commandId.toString());
        value.put("tenantId", tenantId);
        value.put("kind", kind);
        value.put("service", service);
        value.put("context", context);
        value.put("status", status.json());
        value.put("location", location);
        value.put("sha256", sha256);
        value.put("bytes", bytes);
        value.put("error", error);
        value.put("at", at.toString());
        return mapper.writeValueAsString(value);
    }
}
