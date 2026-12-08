package com.elioo.gateway.tenant;

import java.util.List;

import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.edge.GatewayAttributes;

import reactor.core.publisher.Mono;

/**
 * Removes every tenant header a caller sends, on both hosts (header names are compared without regard to case). The
 * values of {@code X-Subject-Ref} stay in the {@code SUBJECT_REFS} attribute, in order, for the gate to judge.
 */
public class TenantHeaderFilter implements WebFilter, Ordered {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        List<String> refs = exchange.getRequest().getHeaders().get(TenantHeaders.SUBJECT_REF);
        exchange.getAttributes().put(GatewayAttributes.SUBJECT_REFS, refs == null ? List.of() : List.copyOf(refs));
        ServerWebExchange clean = exchange.mutate()
                .request(request -> request.headers(headers -> TenantHeaders.STRIPPED.forEach(headers::remove)))
                .build();
        return chain.filter(clean);
    }

    /** After {@code HeaderHygieneFilter} (+10), before {@code TenantRouteFilter} (+12). */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 11;
    }
}
