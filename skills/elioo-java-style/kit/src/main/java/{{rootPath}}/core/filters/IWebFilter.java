package {{root}}.core.filters;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Per-request logging and MDC (GUIDE §7, P1).
 *
 * <ol>
 *   <li>Sets the trace and received-at headers.</li>
 *   <li>Puts traceId, spanId, Method, Uri and Trace-Id in the MDC.</li>
 *   <li>Logs one request line and one response line at INFO: method, path, header NAMES and
 *       content type; status and duration. Never a header value.</li>
 *   <li>Writes the MDC map into the Reactor context, where {@code HooksConfig} picks it up.</li>
 * </ol>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
@Slf4j
public class IWebFilter implements WebFilter {

    private final ObjectProvider<Tracer> tracer;
    private final Clock clock;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        long startedAtNanos = System.nanoTime();
        String traceId = Optional.ofNullable(exchange.getRequest().getHeaders().getFirst(HeaderNames.TRACE_ID))
            .filter(value -> !value.isBlank())
            .orElseGet(IWebFilter::newTraceId);

        ServerWebExchange traced = exchange.mutate()
            .request(builder -> builder.headers(headers -> {
                headers.set(HeaderNames.TRACE_ID, traceId);
                headers.set(HeaderNames.REQUEST_RECEIVED_AT, Instant.now(clock).toString());
            }))
            .build();
        traced.getResponse().getHeaders().set(HeaderNames.TRACE_ID, traceId);

        putMdc(traced.getRequest(), traceId);
        Map<String, String> mdcContextMap = MDC.getCopyOfContextMap();

        logRequest(traced.getRequest());
        logResponse(traced, startedAtNanos);

        return chain.filter(traced)
            .contextWrite(ctx -> mdcContextMap == null ? ctx : ctx.put(MDCKeys.CONTEXT_MAP, mdcContextMap))
            .doFinally(signal -> MDC.clear());
    }

    private void putMdc(ServerHttpRequest request, String traceId) {
        Span span = Optional.ofNullable(tracer.getIfAvailable()).map(Tracer::currentSpan).orElse(null);
        MDC.put(MDCKeys.TRACE_ID, span != null ? span.context().traceId() : traceId);
        MDC.put(MDCKeys.SPAN_ID, span != null ? span.context().spanId() : traceId);
        MDC.put(MDCKeys.METHOD, request.getMethod().name());
        MDC.put(MDCKeys.URI, request.getPath().value());
        MDC.put(MDCKeys.REQUEST_TRACE_ID, traceId);
    }

    private void logRequest(ServerHttpRequest request) {
        if (isNoise(request.getPath().value())) {
            return;
        }
        log.info("Request received: {} {} headers={} contentType={}",
            request.getMethod(),
            request.getPath().value(),
            request.getHeaders().headerNames(),
            request.getHeaders().getContentType());
    }

    private void logResponse(ServerWebExchange exchange, long startedAtNanos) {
        if (isNoise(exchange.getRequest().getPath().value())) {
            return;
        }
        exchange.getResponse().beforeCommit(() -> {
            log.info("Response sent: {} in {} ms",
                exchange.getResponse().getStatusCode(),
                (System.nanoTime() - startedAtNanos) / 1_000_000);
            return Mono.empty();
        });
    }

    /** Health checks and API docs would drown the log. */
    private static boolean isNoise(String path) {
        return path.startsWith("/actuator")
            || path.startsWith("/swagger-ui")
            || path.startsWith("/v3/api-docs")
            || path.startsWith("/webjars");
    }

    private static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
