package com.elioo.gateway.trace;

import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.web.server.ServerWebExchange;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler.TracingContext;

/**
 * The request's trace, read from its server observation: WebFlux starts it before any filter runs and
 * keeps it in the exchange's attributes, with the server span in its tracing context.
 */
public final class CurrentTrace {

    private CurrentTrace() {
    }

    /** The W3C trace id of the request's server span; null when no trace runs. */
    public static String traceId(ServerWebExchange exchange) {
        return ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                .map(observation -> observation.<TracingContext>get(TracingContext.class))
                .map(TracingContext::getSpan)
                .map(Span::context)
                .map(TraceContext::traceId)
                .orElse(null);
    }
}
