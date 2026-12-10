package com.elioo.appointment.core.filters;

/**
 * Header names as String constants, so annotations such as {@code @RequestHeader} can use them.
 */
public final class HeaderNames {

    /**
     * The identity header the gateway sets. Read only in {@code elioo.security.mode=trust-gateway}
     * (demos and PoCs); in standard and strict modes the service verifies the JWT itself and this
     * header means nothing (GUIDE §6, decided: D4).
     */
    public static final String IDENTITY = "x-identity";

    /**
     * The response header {@code Trace-Id}: the request's W3C trace id, the same value as the
     * {@code traceId} on its log lines (GUIDE §7, accepted: P42). Read from a client with no gateway
     * in front, a {@code trace-id} header is only a client id ({@link #CLIENT_REQUEST_ID}), never the
     * trace; no {@code trace-id} header is added to the request or sent downstream.
     */
    public static final String TRACE_ID = "trace-id";

    /**
     * A client's own id for its request: validated ({@link TraceIds#clientRequestId}) and logged as
     * {@code client-request-id}, never used as the trace id (accepted: P42).
     */
    public static final String CLIENT_REQUEST_ID = "client-request-id";

    /** The W3C trace context header; Micrometer Tracing reads it and continues the caller's trace. */
    public static final String TRACEPARENT = "traceparent";

    /** The W3C baggage header (accepted: P42). */
    public static final String BAGGAGE = "baggage";

    /**
     * The person an {@code api-client} token acts for (P51, R16): an opaque reference that becomes the
     * caller's {@code userId} as {@code ref:<value>}. Ignored with any other token.
     */
    public static final String SUBJECT_REF = "x-subject-ref";

    /** When this service received the request (ISO-8601). */
    public static final String REQUEST_RECEIVED_AT = "x-request-received-at";

    private HeaderNames() {
    }
}
