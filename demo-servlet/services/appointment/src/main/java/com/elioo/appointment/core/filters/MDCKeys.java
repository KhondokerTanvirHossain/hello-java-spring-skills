package com.elioo.appointment.core.filters;

/**
 * MDC keys written by {@link IWebFilter} and read by logback-spring.xml (GUIDE §7).
 */
public final class MDCKeys {

    public static final String TRACE_ID = "traceId";
    public static final String SPAN_ID = "spanId";
    public static final String METHOD = "Method";
    public static final String URI = "Uri";
    /** The request's W3C trace id, the same value as {@link #TRACE_ID} (accepted: P42). */
    public static final String REQUEST_TRACE_ID = "Trace-Id";

    /** A client's own id for its request, when it sent a safe one; never the trace id (accepted: P42). */
    public static final String CLIENT_REQUEST_ID = "client-request-id";

    /** The authenticated caller's id: on every line after authentication (decided: D17). */
    public static final String USER_ID = "userId";

    /** The caller's tenant (P51): on every line after authentication, only when the token names one. */
    public static final String TENANT_ID = "tenantId";

    private MDCKeys() {
    }
}
