package com.elioo.gateway.edge;

import java.util.ArrayList;
import java.util.Locale;

import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.filters.HeaderNames;

import lombok.RequiredArgsConstructor;

/**
 * Rewrites the forwarded headers from values the gateway trusts: the client's own are dropped,
 * {@code X-Forwarded-For} is the client address, {@code X-Forwarded-Host} the request's Host, and
 * {@code X-Forwarded-Proto} the incoming value only from a trusted proxy, else the request's scheme.
 * Carries the client's safe {@code trace-id} on as {@code client-request-id}.
 */
@Component
@RequiredArgsConstructor
public class ForwardedHeadersFilter implements HttpHeadersFilter, Ordered {

    private final ClientIpResolver clientIp;

    @Override
    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        HttpHeaders out = new HttpHeaders();
        input.forEach((name, values) -> {
            if (!name.equalsIgnoreCase("Forwarded") && !name.toLowerCase(Locale.ROOT).startsWith("x-forwarded-")) {
                out.put(name, new ArrayList<>(values));
            }
        });
        ServerHttpRequest request = exchange.getRequest();
        String ip = exchange.getAttribute(GatewayAttributes.CLIENT_IP);
        out.set("X-Forwarded-For", ip != null ? ip : clientIp.resolve(request));
        String host = request.getHeaders().getFirst(HttpHeaders.HOST);
        if (host == null) {
            host = request.getURI().getRawAuthority();
        }
        if (host != null) {
            out.set("X-Forwarded-Host", host);
        }
        out.set("X-Forwarded-Proto", proto(request));
        String clientRequestId = exchange.getAttribute(GatewayAttributes.CLIENT_REQUEST_ID);
        if (clientRequestId != null) {
            out.set(HeaderNames.CLIENT_REQUEST_ID, clientRequestId);
        }
        return out;
    }

    private String proto(ServerHttpRequest request) {
        String incoming = request.getHeaders().getFirst("X-Forwarded-Proto");
        if (incoming != null && clientIp.isTrustedRemote(request)
                && ("http".equalsIgnoreCase(incoming.trim()) || "https".equalsIgnoreCase(incoming.trim()))) {
            return incoming.trim().toLowerCase(Locale.ROOT);
        }
        return request.getURI().getScheme();
    }

    @Override
    public int getOrder() {
        return 1000;
    }
}
