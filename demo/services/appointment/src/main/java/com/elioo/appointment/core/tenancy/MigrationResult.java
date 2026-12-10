package com.elioo.appointment.core.tenancy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.json.JsonMapper;

/**
 * One tenant schema's migration (P51, R7): what the migrator logs for it, and what it publishes on
 * {@code platform.tenant-migration.v1}. A failure is named by the exception's simple class name, never its message
 * (D17).
 *
 * @param tenantId   the tenant's slug
 * @param service    the service that migrated it ({@code spring.application.name})
 * @param context    the service's context ({@code elioo.tenancy.context})
 * @param status     whether the schema is migrated
 * @param error      the failure's class name; null when it succeeded
 * @param at         when the migration ended
 * @param database   the database alias of the tenant's placement
 * @param changesets how many changesets this run applied
 * @param millis     how long it took
 */
public record MigrationResult(String tenantId, String service, String context, Status status, String error, Instant at,
        String database, int changesets, long millis) {

    /** The result's status; its JSON form is lower case. */
    public enum Status {
        SUCCEEDED, FAILED;

        /** {@code succeeded} or {@code failed}. */
        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** The {@code platform.tenant-migration.v1} value: exactly the contract's six fields, {@code error} null on success. */
    public String toEventJson(JsonMapper mapper) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("tenantId", tenantId);
        value.put("service", service);
        value.put("context", context);
        value.put("status", status.json());
        value.put("error", error);
        value.put("at", at.toString());
        return mapper.writeValueAsString(value);
    }
}
