package com.elioo.gateway.activity;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One request as the audit service reads it (A§5.6, {@code activity-record-v1.json}). No body, no query
 * string and no header: {@code route} is the masked path, {@code clientIp} the one the gateway resolved.
 * {@code tenantId} is the resolved tenant's slug; it is left out of the JSON when null, so with tenancy off
 * the record is byte for byte the v1 example.
 */
public record ActivityRecord(Instant time, String userId, String method, String route, int status, long durationMs,
        String traceId, String clientIp, String appVersion, String platform, String gatewayInstance,
        @JsonInclude(JsonInclude.Include.NON_NULL) String tenantId) {

    /** The Kafka key: the user, else the client address (null only when the request never got one); with a tenant, prefixed {@code <slug>:}. */
    public String key() {
        String id = userId != null ? userId : clientIp;
        return tenantId != null ? tenantId + ":" + id : id;
    }
}
