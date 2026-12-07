package com.elioo.audit.ingest;

import java.time.Instant;

/**
 * One request the gateway answered (spec §5.6), as the service stores it: every value already bounded
 * and safe to insert ({@link ActivityRecordReader}).
 *
 * @param time            when the gateway answered; the partition key
 * @param userId          the token's subject; null for a public route
 * @param method          the HTTP method
 * @param route           the path with id segments masked as {@code {id}} and no query string
 * @param status          the HTTP status answered
 * @param durationMs      how long the gateway took
 * @param traceId         the request's trace id
 * @param clientIp        the caller's address as an IP literal Postgres reads, or null when it was not one
 * @param appVersion      the client app's version
 * @param platform        the client's platform
 * @param gatewayInstance which gateway instance answered
 */
public record ActivityRecord(Instant time, String userId, String method, String route, int status, int durationMs,
        String traceId, String clientIp, String appVersion, String platform, String gatewayInstance) {
}
