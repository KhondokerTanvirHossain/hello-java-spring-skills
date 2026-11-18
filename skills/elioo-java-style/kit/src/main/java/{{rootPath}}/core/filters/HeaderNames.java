package {{root}}.core.filters;

/**
 * Header names as String constants, so annotations such as {@code @RequestHeader} can use them.
 */
public final class HeaderNames {

    /**
     * The identity the edge injects after verifying the token. Set this to the name your edge
     * uses; the service never re-validates the token.
     */
    public static final String IDENTITY = "x-identity";

    /** Correlates one request across services; generated here when the caller sends none. */
    public static final String TRACE_ID = "trace-id";

    /** When this service received the request (ISO-8601). */
    public static final String REQUEST_RECEIVED_AT = "x-request-received-at";

    private HeaderNames() {
    }
}
