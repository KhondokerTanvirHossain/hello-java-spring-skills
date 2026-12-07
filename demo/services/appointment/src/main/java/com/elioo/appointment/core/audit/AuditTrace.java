package com.elioo.appointment.core.audit;

/**
 * The request an audited action belongs to; either may be null (a job has no request).
 *
 * @param traceId         the W3C trace id
 * @param clientRequestId the client's request id header
 */
public record AuditTrace(String traceId, String clientRequestId) {
}
