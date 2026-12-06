package com.elioo.gateway.route;

import java.util.Map;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.gateway.edge.GatewayAttributes;

/**
 * One Spring Cloud Gateway route per {@link RouteTarget}. The route table has already chosen: a route's
 * predicate only asks whether the chosen target is this one, so a request nobody resolved reaches no
 * route and WebFlux answers 404.
 */
@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayRoutes {

    @Bean
    public RouteLocator gatewayRouteLocator(RouteLocatorBuilder builder, RouteTable routeTable,
            GatewayProperties properties) {
        RouteLocatorBuilder.Builder routes = builder.routes();
        long connectMs = properties.connectTimeout().toMillis();
        for (RouteTarget target : routeTable.targets()) {
            routes.route(target.routeId(), spec -> spec
                    .predicate(exchange -> exchange.getAttribute(GatewayAttributes.ROUTE_TARGET) instanceof RouteTarget chosen
                            && chosen.routeId().equals(target.routeId()))
                    .filters(f -> target.authHost() ? f.preserveHostHeader() : f)
                    .metadata(Map.of(
                            RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, target.responseTimeout().toMillis(),
                            RouteMetadataUtils.CONNECT_TIMEOUT_ATTR, connectMs))
                    .uri(target.uri()));
        }
        return routes.build();
    }
}
