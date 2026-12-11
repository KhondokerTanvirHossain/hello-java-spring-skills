package com.elioo.gateway.activity;

import java.net.InetAddress;
import java.time.Clock;
import java.time.Instant;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.tenant.TenantRecord;

/**
 * Builds the request's activity record and offers it to the queue: nothing else, never a Kafka call.
 * {@code IWebFilter} calls it at the one point where it writes the access line, once per request, whatever
 * way the request ended (served, refused, failed or abandoned by the client), so every request is
 * recorded. A request no status was ever set on (a client that left first) is recorded as 499, the code
 * the audit service accepts for it; the access line shows 0.
 */
public final class ActivityRecorder {

    static final int CLIENT_CLOSED = 499;
    private final ActivityQueue queue;
    private final Clock clock;
    private final String instance;

    public ActivityRecorder(ActivityQueue queue, Clock clock) {
        this.queue = queue;
        this.clock = clock;
        this.instance = instance();
    }

    public void record(ServerWebExchange exchange, String traceId, long durationMs) {
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        ClientAgent agent = UserAgents.parse(exchange.getRequest().getHeaders().getFirst(HttpHeaders.USER_AGENT));
        Instant now = clock.instant();
        queue.offer(new ActivityRecord(now.minusMillis(durationMs),
                exchange.getAttribute(GatewayAttributes.USER_ID),
                exchange.getRequest().getMethod().name(),
                RouteMasks.mask(exchange.getRequest().getPath().value()),
                status != null ? status.value() : CLIENT_CLOSED, durationMs, traceId,
                exchange.getAttribute(GatewayAttributes.CLIENT_IP), agent.appVersion(), agent.platform(), instance,
                tenantId(exchange)));
    }

    private static String tenantId(ServerWebExchange exchange) {
        TenantRecord tenant = exchange.getAttribute(GatewayAttributes.TENANT);
        return tenant != null ? tenant.id() : null;
    }

    private static String instance() {
        String host = System.getenv("HOSTNAME");
        if (host != null && !host.isBlank()) {
            return host;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (java.io.IOException e) {
            return "unknown";
        }
    }
}
