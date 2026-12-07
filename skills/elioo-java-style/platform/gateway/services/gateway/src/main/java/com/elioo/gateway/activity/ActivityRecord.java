package com.elioo.gateway.activity;

import java.time.Instant;

/**
 * One request as the audit service reads it (A§5.6, {@code activity-record-v1.json}). No body, no query
 * string and no header: {@code route} is the masked path, {@code clientIp} the one the gateway resolved.
 */
public record ActivityRecord(Instant time, String userId, String method, String route, int status, long durationMs,
        String traceId, String clientIp, String appVersion, String platform, String gatewayInstance) {

    /** The Kafka key: the user, else the client address (null only when the request never got one). */
    public String key() {
        return userId != null ? userId : clientIp;
    }
}
