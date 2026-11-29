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

    /** Correlates one request across services; generated here when the caller sends none. */
    public static final String TRACE_ID = "trace-id";

    /** When this service received the request (ISO-8601). */
    public static final String REQUEST_RECEIVED_AT = "x-request-received-at";

    private HeaderNames() {
    }
}
