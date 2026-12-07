package com.elioo.gateway.resilience;

import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.RouteTarget;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * The call to the service, inside its breaker and time limiter. It sits just before Netty routes the
 * call, and the call ends when the response headers arrive: the body streams in the write filter,
 * which wraps this one, so a long download is never cut by the time limiter. A GET or HEAD whose
 * connection could not be made is tried once more, inside the same breaker call; nothing else ever is.
 * An open breaker answers 503 with no fallback data.
 */
@Component
@RequiredArgsConstructor
public class UpstreamCallFilter implements GlobalFilter, Ordered {

    private final ReactiveCircuitBreakerFactory<?, ?> breakers;
    private final BreakerProperties properties;
    private final Refusals refusals;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        if (target == null) {
            return chain.filter(exchange);
        }
        Mono<Integer> attempt = Mono.defer(() -> {
            ServerWebExchangeUtils.reset(exchange);
            return chain.filter(exchange);
        }).then(Mono.fromSupplier(() -> status(exchange)));
        if (retryable(exchange.getRequest().getMethod())) {
            attempt = attempt.retryWhen(Retry.max(1).filter(UpstreamFailures::isConnectFailure)
                    .onRetryExhaustedThrow((spec, signal) -> signal.failure()));
        }
        return breakers.create(target.routeId()).run(attempt, Mono::error).then()
                .onErrorResume(CallNotPermittedException.class,
                        e -> refusals.refuse(exchange, ErrorCode.SERVICE_UNAVAILABLE, properties.open()));
    }

    private static boolean retryable(HttpMethod method) {
        return HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method);
    }

    private static int status(ServerWebExchange exchange) {
        HttpStatusCode status = exchange.getResponse().getStatusCode();
        return status == null ? 200 : status.value();
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 1;
    }
}
