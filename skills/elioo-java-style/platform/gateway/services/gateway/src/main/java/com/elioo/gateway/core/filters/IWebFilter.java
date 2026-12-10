package com.elioo.gateway.core.filters;

import static net.logstash.logback.argument.StructuredArguments.kv;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.activity.ActivityRecorder;
import com.elioo.gateway.activity.RouteMasks;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.route.RouteTarget;
import com.elioo.gateway.tenant.TenantRecord;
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
 *       activity records), never in a metric tag or a span attribute. The status is the one the response
 *       carries when the line is written, and 0 when none was ever set (a client that left first).</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class IWebFilter implements WebFilter {

    private static final String NONE = "-";

    /** Each open request's line, by its response, until it is written. */
    private final Map<ServerHttpResponse, Runnable> pending = new ConcurrentHashMap<>();
    /** Makes the request's activity record (A§5.6) at the same moment; none when activity is off. */
    private final ObjectProvider<ActivityRecorder> activity;

    public IWebFilter() {
        this(null);
    }

    @Autowired
    public IWebFilter(ObjectProvider<ActivityRecorder> activity) {
        this.activity = activity;
    }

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

        // One line per request. A chain that completes or is cancelled, or fails after the response has
        // committed, is logged here. A chain that fails before the commit is answered by the exception
        // handlers, which run after this filter, so it is logged by AccessLineLastResort once the whole
        // request is over, with the status they chose, and even when a client abort stops them
        // ({@link #finish}). Whichever comes first writes the line; the other finds it written.
        AtomicBoolean logged = new AtomicBoolean();
        pending.put(exchange.getResponse(),
                () -> logOnce(logged, exchange, traceId, clientRequestId, startedAtNanos));
        return chain.filter(exchange)
                .doFinally(signal -> {
                    if (signal != SignalType.ON_ERROR || exchange.getResponse().isCommitted()) {
                        finish(exchange.getResponse());
                    }
                })
                .contextWrite(context);
    }

    /** Writes the request's line if it has not been written; called with the raw response of the request. */
    public void finish(ServerHttpResponse response) {
        Runnable line = pending.remove(response);
        if (line != null) {
            line.run();
        }
    }

    private void logOnce(AtomicBoolean logged, ServerWebExchange exchange, String traceId, String clientRequestId,
            long startedAtNanos) {
        if (logged.compareAndSet(false, true)) {
            accessLine(exchange, traceId, clientRequestId, startedAtNanos);
            recordActivity(exchange, traceId, startedAtNanos);
        }
    }

    /** One activity record, offered to the queue and nothing more; a failure here never reaches the request. */
    private void recordActivity(ServerWebExchange exchange, String traceId, long startedAtNanos) {
        ActivityRecorder recorder = activity != null ? activity.getIfAvailable() : null;
        if (recorder == null) {
            return;
        }
        try {
            recorder.record(exchange, traceId, (System.nanoTime() - startedAtNanos) / 1_000_000);
        } catch (RuntimeException e) {
            log.warn("activity record not made: {}", e.toString());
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

    private static Object[] withTenant(Object[] fields, String tenantId) {
        Object[] all = Arrays.copyOf(fields, fields.length + 1);
        all[fields.length] = tenantId;
        return all;
    }

    private void accessLine(ServerWebExchange exchange, String traceId, String clientRequestId, long startedAtNanos) {
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        String userId = exchange.getAttribute(GatewayAttributes.USER_ID);
        String clientIp = exchange.getAttribute(GatewayAttributes.CLIENT_IP);
        TenantRecord tenant = exchange.getAttribute(GatewayAttributes.TENANT);
        String tenantId = tenant != null ? tenant.id() : null;
        // The ids go in the MDC for this one call, so each JSON field appears once, whichever thread
        // writes the line (an error is written on one the request's context never reached).
        Map<String, String> previous = new HashMap<>();
        putMdc(previous, MDCKeys.TRACE_ID, traceId);
        putMdc(previous, MDCKeys.REQUEST_TRACE_ID, traceId);
        putMdc(previous, MDCKeys.CLIENT_REQUEST_ID, clientRequestId);
        putMdc(previous, MDCKeys.USER_ID, userId);
        // Like userId: the request's tenant or nothing (null clears a stale one a thread was left holding),
        // and the thread's own value is put back below. With tenancy off nothing is ever there to clear.
        putMdc(previous, MDCKeys.TENANT_ID, tenantId);
        try {
            Object[] fields = {
                kv("method", exchange.getRequest().getMethod().name()),
                kv("routeId", target != null ? target.routeId() : NONE),
                kv("path", RouteMasks.mask(exchange.getRequest().getPath().value())),
                kv("status", status != null ? status.value() : 0),
                kv("durationMs", (System.nanoTime() - startedAtNanos) / 1_000_000),
                traceId, clientRequestId, userId, kv("clientIp", clientIp)};
            if (tenantId == null) {
                log.info("access {} {} {} {} {} traceId={} client-request-id={} userId={} {}", fields);
            } else {
                log.info("access {} {} {} {} {} traceId={} client-request-id={} userId={} {} tenantId={}",
                        withTenant(fields, tenantId));
            }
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
