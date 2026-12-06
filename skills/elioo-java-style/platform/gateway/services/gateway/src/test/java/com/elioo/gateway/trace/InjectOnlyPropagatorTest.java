package com.elioo.gateway.trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapSetter;

class InjectOnlyPropagatorTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";

    private final InjectOnlyPropagator propagator = new InjectOnlyPropagator();
    private final TextMapGetter<Map<String, String>> getter = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };
    private final TextMapSetter<Map<String, String>> setter = Map::put;

    @Test
    void extractIgnoresTraceparentAndBaggage() {
        Map<String, String> carrier = new HashMap<>();
        carrier.put("traceparent", "00-" + TRACE_ID + "-" + SPAN_ID + "-01");
        carrier.put("tracestate", "a=b");
        carrier.put("baggage", "userId=evil");

        Context extracted = propagator.extract(Context.root(), carrier, getter);

        assertThat(Span.fromContext(extracted).getSpanContext().isValid()).isFalse();
        assertThat(Baggage.fromContext(extracted).isEmpty()).isTrue();
    }

    @Test
    void injectWritesTraceparent() {
        SpanContext spanContext = SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault());
        Context context = Context.root().with(Span.wrap(spanContext));
        Map<String, String> carrier = new HashMap<>();

        propagator.inject(context, carrier, setter);

        assertThat(carrier.get("traceparent")).isEqualTo("00-" + TRACE_ID + "-" + SPAN_ID + "-01");
    }

    @Test
    void injectWritesBaggage() {
        Context context = Context.root().with(Baggage.builder().put("k", "v").build());
        Map<String, String> carrier = new HashMap<>();

        propagator.inject(context, carrier, setter);

        assertThat(carrier.get("baggage")).isEqualTo("k=v");
    }

    @Test
    void fieldsNameTheHeadersItWrites() {
        assertThat(propagator.fields()).contains("traceparent", "tracestate", "baggage");
    }
}
