package com.elioo.gateway.core.filters;

import static net.logstash.logback.argument.StructuredArguments.kv;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.activity.RouteMasks;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.route.RouteTarget;
import com.elioo.gateway.trace.CurrentTrace;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.util.context.Context;

/**
 * The gateway's request filter (GUIDE §7, P42, P43, P49), adapted from the kit's {@code IWebFilter}
 * ({@code kit/reactive/.../core/filters/IWebFilter.java}). This copy is the gateway's own and is not
 * drift-checked. What differs from the kit's:
 * <ul>
 *   <li>{@code Trace-Id} is the current W3C trace id, read from the {@code Tracer}'s span through the
 *       request's server observation ({@link CurrentTrace}); the gateway's propagator never extracts a
 *       client's {@code traceparent}, so it is always a trace this gateway started.</li>
 *   <li>The client's own id is read from the {@code trace-id} header only. A {@code client-request-id}
 *       header from outside is never believed, and header hygiene removes it. So the access line and
 *       the service see one id: the one from {@code trace-id}, validated, which the gateway sends on as
 *       {@code client-request-id} ({@link GatewayAttributes#CLIENT_REQUEST_ID}).</li>
 *   <li>No request line, and no {@code x-request-received-at}. The gateway writes one access line per
 *       request instead, once the response is done: method, route id, masked path ({@link RouteMasks}),
 *       status, duration, {@code userId}, {@code traceId}, {@code client-request-id} and the client IP.
 *       Never a header value, a query string or a body. The client IP is in this line only (and in
 *       activity records), never in a metric tag or a span attribute.</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class IWebFilter implements WebFilter {

    private static final String NONE = "-";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        long startedAtNanos = System.nanoTime();
        String traceId = TraceIds.w3cOrNew(CurrentTrace.traceId(exchange));
        String clientRequestId = TraceIds.clientRequestId(exchange.getRequest().getHeaders().getFirst(HeaderNames.TRACE_ID))
                .orElse(null);
        exchange.getResponse().getHeaders().set(HeaderNames.TRACE_ID, traceId);

        ServerHttpRequest request = exchange.getRequest();
        Context requestContext = Context.of(
                MDCKeys.REQUEST_TRACE_ID, traceId,
                MDCKeys.METHOD, request.getMethod().name(),
                MDCKeys.URI, request.getPath().value());
        Context context = clientRequestId != null
                ? requestContext.put(MDCKeys.CLIENT_REQUEST_ID, clientRequestId)
                : requestContext;

        // Once per request. A completed or cancelled chain, or an error after the response has committed
        // (a service's body that breaks mid-stream), has its status already: the line is written then.
        // An error before the commit is answered by the exception handlers after the chain, with the
        // status they choose, so that line waits for the response to commit.
        AtomicBoolean logged = new AtomicBoolean();
        AtomicBoolean failed = new AtomicBoolean();
        exchange.getResponse().beforeCommit(() -> {
            if (failed.get()) {
                logOnce(logged, exchange, traceId, clientRequestId, startedAtNanos);
            }
            return Mono.empty();
        });
        return chain.filter(exchange)
                .doOnError(error -> failed.set(true))
                .doFinally(signal -> {
                    if (signal != SignalType.ON_ERROR || exchange.getResponse().isCommitted()) {
                        logOnce(logged, exchange, traceId, clientRequestId, startedAtNanos);
                    }
                })
                .contextWrite(context);
    }

    private void logOnce(AtomicBoolean logged, ServerWebExchange exchange, String traceId, String clientRequestId,
            long startedAtNanos) {
        if (logged.compareAndSet(false, true)) {
            accessLine(exchange, traceId, clientRequestId, startedAtNanos);
        }
    }

    private static void putMdc(Map<String, String> previous, String key, String value) {
        previous.put(key, MDC.get(key));
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }

    private void accessLine(ServerWebExchange exchange, String traceId, String clientRequestId, long startedAtNanos) {
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        String userId = exchange.getAttribute(GatewayAttributes.USER_ID);
        String clientIp = exchange.getAttribute(GatewayAttributes.CLIENT_IP);
        // The ids go in the MDC for this one call, so each JSON field appears once, whichever thread
        // writes the line (an error is written on one the request's context never reached).
        Map<String, String> previous = new HashMap<>();
        putMdc(previous, MDCKeys.TRACE_ID, traceId);
        putMdc(previous, MDCKeys.REQUEST_TRACE_ID, traceId);
        putMdc(previous, MDCKeys.CLIENT_REQUEST_ID, clientRequestId);
        putMdc(previous, MDCKeys.USER_ID, userId);
        try {
            log.info("access {} {} {} {} {} traceId={} client-request-id={} userId={} {}",
                    kv("method", exchange.getRequest().getMethod().name()),
                    kv("routeId", target != null ? target.routeId() : NONE),
                    kv("path", RouteMasks.mask(exchange.getRequest().getPath().value())),
                    kv("status", status != null ? status.value() : 0),
                    kv("durationMs", (System.nanoTime() - startedAtNanos) / 1_000_000),
                    traceId, clientRequestId, userId, kv("clientIp", clientIp));
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) {
                    MDC.remove(key);
                } else {
                    MDC.put(key, value);
                }
            });
        }
    }
}
