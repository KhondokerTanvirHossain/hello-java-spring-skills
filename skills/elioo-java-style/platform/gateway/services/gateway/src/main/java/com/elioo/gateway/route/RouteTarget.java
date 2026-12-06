package com.elioo.gateway.route;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;

import org.springframework.util.unit.DataSize;

import com.elioo.gateway.route.GatewayProperties.RouteRateLimit;

/**
 * Where a request goes and under which limits. The route id is also the name of its circuit breaker
 * and the tag on its metrics.
 */
public record RouteTarget(String routeId, URI uri, Duration responseTimeout, DataSize bodyLimit,
        Optional<RouteRateLimit> rateLimit, boolean publicRoute, boolean authHost) {
}
