package {{root}}.core.messaging;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/**
 * The request's trace context as outbox headers, and back (spec §5.5): the row stores the
 * request's {@code traceparent} and {@code baggage}, so the relay's producer span continues the
 * request's trace and the consumer's log lines carry its {@code traceId} and {@code userId}.
 *
 * <p>Written with the telemetry kit's {@link Propagator} (P42): W3C trace context, and the
 * {@code userId} baggage as {@code management.tracing.baggage.remote-fields} names it.
 */
public final class TraceContextCodec {

    private static final List<String> STORED = List.of(CloudEventHeaders.TRACEPARENT, CloudEventHeaders.BAGGAGE);

    private final Tracer tracer;
    private final Propagator propagator;

    public TraceContextCodec(Tracer tracer, Propagator propagator) {
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        this.propagator = Objects.requireNonNull(propagator, "propagator");
    }

    /**
     * The current context's {@code traceparent} and {@code baggage}, as the propagator writes them
     * on an outbound call; empty when no span is current. Nothing else the propagator writes is
     * kept (Boot also sends a remote field under its own name).
     */
    public Map<String, String> capture() {
        TraceContext context = tracer.currentTraceContext().context();
        if (context == null) {
            return Map.of();
        }
        Map<String, String> written = new HashMap<>();
        propagator.inject(context, written, Map::put);
        Map<String, String> stored = new LinkedHashMap<>();
        for (String header : STORED) {
            String value = written.get(header);
            if (value != null && !value.isBlank()) {
                stored.put(header, value);
            }
        }
        return stored;
    }

    /**
     * Opens the stored context as the current one, for the relay's producer span; closing it
     * restores what was current before.
     *
     * @param stored the row's headers
     */
    public AutoCloseable openStored(Map<String, String> stored) {
        throw new UnsupportedOperationException("TraceContextCodec.openStored comes with the relay");
    }
}
