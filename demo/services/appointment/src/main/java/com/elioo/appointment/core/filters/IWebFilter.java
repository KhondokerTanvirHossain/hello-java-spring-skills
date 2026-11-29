package com.elioo.appointment.core.filters;

import java.time.Clock;
import java.time.Instant;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * Per-request logging and context (GUIDE §7, P1, decided: D18).
 *
 * <ol>
 *   <li>Takes the client's {@code trace-id} if it is safe ({@link TraceIds}), else makes one, and
 *       returns it in the response header.</li>
 *   <li>Writes {@code Trace-Id}, {@code Method} and {@code Uri} into the Reactor context; Boot's
 *       context propagation puts them in the MDC on every thread (ContextPropagationConfig).</li>
 *   <li>Logs one request line and one response line at INFO: method, path, header NAMES and
 *       content type; status and duration. Never a header value.</li>
 * </ol>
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
        String traceId = TraceIds.acceptOrNew(exchange.getRequest().getHeaders().getFirst(HeaderNames.TRACE_ID));

        ServerWebExchange traced = exchange.mutate()
            .request(builder -> builder.headers(headers -> {
                headers.set(HeaderNames.TRACE_ID, traceId);
                headers.set(HeaderNames.REQUEST_RECEIVED_AT, Instant.now(clock).toString());
            }))
            .build();
        traced.getResponse().getHeaders().set(HeaderNames.TRACE_ID, traceId);

        ServerHttpRequest request = traced.getRequest();
        boolean logged = properties.enabled() && !isSkipped(request.getPath().value());
        Context context = Context.of(
            MDCKeys.REQUEST_TRACE_ID, traceId,
            MDCKeys.METHOD, request.getMethod().name(),
            MDCKeys.URI, request.getPath().value());

        return Mono.defer(() -> {
                if (logged) {
                    logRequest(request);
                    logResponse(traced, startedAtNanos);
                }
                return chain.filter(traced);
            })
            .contextWrite(context);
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
