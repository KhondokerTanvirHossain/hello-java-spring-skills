package com.elioo.appointment.core.messaging;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.micrometer.tracing.CurrentTraceContext;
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
    /** W3C {@code traceparent}: version, trace id, parent span id, flags; lower-case hex. */
    private static final Pattern TRACEPARENT = Pattern.compile(
            "^([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$");
    private static final String INVALID_VERSION = "ff";
    private static final String NO_TRACE = "0".repeat(32);
    private static final String NO_SPAN = "0".repeat(16);
    private static final int SAMPLED = 0x01;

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
     * Opens the stored context as the current one, for the relay's producer span: the span the
     * {@code traceparent} names becomes the parent, and each stored {@code baggage} entry is in
     * scope, so the producer observation sends both on. Only the row's context: whatever span or
     * baggage the sending thread holds is put aside first (an empty context is opened), so a row with
     * no stored context, or one that is not valid W3C, starts a new trace with no baggage, and a row's
     * baggage is its own. Closing the scope restores what was current before.
     *
     * <p>The tracer's context only: an {@code Observation} current on the sending thread would still be
     * the producer observation's parent. The relay's own thread never holds one.
     *
     * @param stored the row's headers
     */
    public Scope openStored(Map<String, String> stored) {
        CurrentTraceContext.Scope empty = tracer.currentTraceContext().maybeScope(null);
        TraceContext parent = parentOf(stored == null ? null : stored.get(CloudEventHeaders.TRACEPARENT));
        if (parent == null) {
            return empty::close;
        }
        List<Runnable> opened = new ArrayList<>(List.of(empty::close));
        try {
            opened.add(tracer.currentTraceContext().newScope(parent)::close);
            baggageOf(stored.get(CloudEventHeaders.BAGGAGE)).forEach((name, value) ->
                    opened.add(tracer.createBaggageInScope(parent, name, value)::close));
        } catch (RuntimeException e) {
            close(opened);
            throw e;
        }
        return () -> close(opened);
    }

    /** Closes the scopes in reverse order of opening: the baggage's, the context's, the empty one. */
    private static void close(List<Runnable> opened) {
        for (int i = opened.size() - 1; i >= 0; i--) {
            opened.get(i).run();
        }
    }

    /** The context a valid W3C {@code traceparent} names, or null. */
    private TraceContext parentOf(String traceparent) {
        if (traceparent == null) {
            return null;
        }
        Matcher parts = TRACEPARENT.matcher(traceparent.strip());
        if (!parts.matches() || INVALID_VERSION.equals(parts.group(1))
                || NO_TRACE.equals(parts.group(2)) || NO_SPAN.equals(parts.group(3))) {
            return null;
        }
        boolean sampled = (Integer.parseInt(parts.group(4), 16) & SAMPLED) != 0;
        return tracer.traceContextBuilder()
                .traceId(parts.group(2))
                .spanId(parts.group(3))
                .sampled(sampled)
                .build();
    }

    /**
     * The entries of a W3C {@code baggage} header ({@code name=value;properties,...}), values
     * percent-decoded; entries without a name or an {@code =} are skipped.
     */
    static Map<String, String> baggageOf(String header) {
        Map<String, String> entries = new LinkedHashMap<>();
        if (header == null || header.isBlank()) {
            return entries;
        }
        for (String member : header.split(",")) {
            String pair = member.split(";", 2)[0];
            int equals = pair.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String name = pair.substring(0, equals).strip();
            String value = pair.substring(equals + 1).strip();
            if (name.isEmpty()) {
                continue;
            }
            try {
                // '+' is a literal in baggage, not a space as URLDecoder would read it.
                entries.put(name, URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                // A malformed escape: the entry is not W3C baggage, and the others still are.
            }
        }
        return entries;
    }

    /** A scope {@link #openStored} opened; closing it never throws. */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {

        @Override
        void close();
    }
}
