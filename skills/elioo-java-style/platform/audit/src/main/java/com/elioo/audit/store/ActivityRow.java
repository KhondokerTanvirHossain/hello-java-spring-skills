package com.elioo.audit.store;

import java.time.Instant;
import java.util.UUID;

/**
 * One gateway activity record as the console reads it (GUIDE §17).
 *
 * @param route    the path with id segments masked as {@code {id}}, no query string
 * @param clientIp the caller's address as text, without a prefix length; null when the gateway sent none
 */
public record ActivityRow(UUID id, Instant occurredAt, String userId, String method, String route, int status,
        int durationMs, String traceId, String clientIp, String appVersion, String platform,
        String gatewayInstance) {
}
