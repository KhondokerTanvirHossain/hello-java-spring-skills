package com.elioo.appointment.core.filters;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The ids a request is logged under (GUIDE §7, accepted: P42).
 *
 * <ul>
 *   <li>{@code Trace-Id} is the W3C trace id: the current span's when tracing runs, else a new one.</li>
 *   <li>A client's own id ({@code client-request-id}, or {@code trace-id} with no gateway in front) is
 *       kept only if it is letters, digits and dashes, 64 at most, and is never the trace id. Anything
 *       else (a newline that forges a log line, a payload) is dropped, not replaced.</li>
 * </ul>
 */
public final class TraceIds {

    private static final Pattern W3C_TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final String INVALID_TRACE_ID = "0".repeat(32);
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private TraceIds() {
    }

    /** traceId when it is a valid W3C trace id (32 lowercase hex, not all zeros); else a new random one. */
    public static String w3cOrNew(String traceId) {
        if (traceId != null && W3C_TRACE_ID.matcher(traceId).matches() && !INVALID_TRACE_ID.equals(traceId)) {
            return traceId;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** The client's id when it is safe to log; empty otherwise. */
    public static Optional<String> clientRequestId(String candidate) {
        if (candidate != null && CLIENT_ID.matcher(candidate).matches()) {
            return Optional.of(candidate);
        }
        return Optional.empty();
    }
}
