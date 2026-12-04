package com.elioo.appointment.core.filters;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler.TracingContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * Per-request logging and context (GUIDE §7, P1, decided: D18; accepted: P42).
 *
 * <ol>
 *   <li>{@code Trace-Id} is the request's W3C trace id: the caller's, continued from its
 *       {@code traceparent}, or a new trace's. With no trace running (no tracer, as in a slice test)
 *       it is a new random id ({@link TraceIds#w3cOrNew}). It is returned in the response header.</li>
 *   <li>A client's own id, {@code client-request-id} or else a bare {@code trace-id}, is kept only if
 *       it is safe ({@link TraceIds#clientRequestId}) and logged as {@code client-request-id}; it is
 *       never the trace id. No {@code trace-id} header is added to the request.</li>
 *   <li>Writes {@code Trace-Id}, {@code client-request-id} (when present), {@code Method} and
 *       {@code Uri} into the Reactor context; Boot's context propagation puts them in the MDC on
 *       every thread (ContextPropagationConfig).</li>
 *   <li>Logs one request line and one response line at INFO: method, path, header NAMES and
 *       content type; status and duration. Never a header value.</li>
 * </ol>
 *
 * <p>The trace id is read from the request's observation, which WebFlux starts before any
 * {@code WebFilter} runs and keeps in the exchange's attributes
 * ({@code ServerRequestObservationContext.findCurrent}): its tracing context holds the server span,
 * continued from the caller's {@code traceparent}. That lookup finds the span in the running service
 * ({@code LogContextIntegrationTest.traceparentContinuesTheTrace}), so the fallback of opening the
 * observation's scope to read the tracer's current span is not used.
 *
 * <p>Changed through {@code elioo.web.request-log.*} ({@link RequestLogProperties}), not replaced.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
@Slf4j
public class IWebFilter implements WebFilter {

    private final Clock clock;
    private final RequestLogProperties properties;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        long startedAtNanos = System.nanoTime();
        String traceId = TraceIds.w3cOrNew(currentTraceId(exchange));
        Optional<String> clientRequestId = clientRequestId(exchange.getRequest());

        ServerWebExchange traced = exchange.mutate()
            .request(builder -> builder.headers(headers ->
                headers.set(HeaderNames.REQUEST_RECEIVED_AT, Instant.now(clock).toString())))
            .build();
        traced.getResponse().getHeaders().set(HeaderNames.TRACE_ID, traceId);

        ServerHttpRequest request = traced.getRequest();
        boolean logged = properties.enabled() && !isSkipped(request.getPath().value());
        Context requestContext = Context.of(
            MDCKeys.REQUEST_TRACE_ID, traceId,
            MDCKeys.METHOD, request.getMethod().name(),
            MDCKeys.URI, request.getPath().value());
        Context context = clientRequestId
            .map(id -> requestContext.put(MDCKeys.CLIENT_REQUEST_ID, id))
            .orElse(requestContext);

        return Mono.defer(() -> {
                if (logged) {
                    logRequest(request);
                    logResponse(traced, startedAtNanos);
                }
                return chain.filter(traced);
            })
            .contextWrite(context);
    }

    /** The trace id of the request's server span; null when no trace runs. */
    private static String currentTraceId(ServerWebExchange exchange) {
        return ServerRequestObservationContext.findCurrent(exchange.getAttributes())
            .map(observation -> observation.<TracingContext>get(TracingContext.class))
            .map(TracingContext::getSpan)
            .map(Span::context)
            .map(TraceContext::traceId)
            .orElse(null);
    }

    /** client-request-id, else a bare trace-id: only if it is safe to log. */
    private static Optional<String> clientRequestId(ServerHttpRequest request) {
        String clientRequestId = request.getHeaders().getFirst(HeaderNames.CLIENT_REQUEST_ID);
        return TraceIds.clientRequestId(clientRequestId != null
            ? clientRequestId
            : request.getHeaders().getFirst(HeaderNames.TRACE_ID));
    }

    private void logRequest(ServerHttpRequest request) {
        log.info("Request received: {} {} headers={} contentType={}",
            request.getMethod(),
            request.getPath().value(),
            request.getHeaders().headerNames(),
            request.getHeaders().getContentType());
    }

    private void logResponse(ServerWebExchange exchange, long startedAtNanos) {
        exchange.getResponse().beforeCommit(() -> {
            log.info("Response sent: {} in {} ms",
                exchange.getResponse().getStatusCode(),
                (System.nanoTime() - startedAtNanos) / 1_000_000);
            return Mono.empty();
        });
    }

    private boolean isSkipped(String path) {
        return properties.skipPaths().stream().anyMatch(path::startsWith);
    }
}
