package {{root}}.core.filters;

/**
 * MDC keys written by {@link IWebFilter} and read by logback-spring.xml (GUIDE §7).
 */
public final class MDCKeys {

    public static final String TRACE_ID = "traceId";
    public static final String SPAN_ID = "spanId";
    public static final String METHOD = "Method";
    public static final String URI = "Uri";
    public static final String REQUEST_TRACE_ID = "Trace-Id";

    /** Reactor context key under which the filter stores the MDC map for {@code HooksConfig}. */
    public static final String CONTEXT_MAP = "mdcContextMap";

    private MDCKeys() {
    }
}
