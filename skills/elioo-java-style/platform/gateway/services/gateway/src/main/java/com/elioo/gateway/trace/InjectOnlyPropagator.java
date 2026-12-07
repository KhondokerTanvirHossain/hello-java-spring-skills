package com.elioo.gateway.trace;

import java.util.Collection;

import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;

/**
 * The gateway's only propagator (P42, P49): it writes {@code traceparent}, {@code tracestate} and
 * {@code baggage} on what goes downstream and never reads them from what comes in. The gateway is the
 * edge, so a trace id, a sampling decision or a baggage entry sent by a client is not to be believed:
 * every request starts a new trace.
 */
public final class InjectOnlyPropagator implements TextMapPropagator {

    private final TextMapPropagator delegate =
            TextMapPropagator.composite(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());

    @Override
    public Collection<String> fields() {
        return delegate.fields();
    }

    @Override
    public <C> void inject(Context context, C carrier, TextMapSetter<C> setter) {
        delegate.inject(context, carrier, setter);
    }

    /** Never reads the carrier: the context comes back as it was given. */
    @Override
    public <C> Context extract(Context context, C carrier, TextMapGetter<C> getter) {
        return context;
    }
}
