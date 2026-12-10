package com.elioo.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.util.unit.DataSize;

import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.GatewayProperties.RouteRateLimit;
import com.elioo.gateway.route.RouteTarget;
import com.elioo.gateway.tenant.TenantMode;
import com.elioo.gateway.tenant.TenantRecord;
import com.elioo.gateway.tenant.TenantStatus;

import reactor.core.publisher.Mono;

/**
 * The user and route layers' keys. Tenancy off (no tenant on the exchange) they are today's; with a tenant they carry
 * its slug, as a subject reference ({@code ref:<id>}) is unique only inside its tenant (T section 5.3).
 */
class UserAndRouteKeysTest {

    private static final RouteTarget LIMITED = new RouteTarget("appointment", URI.create("http://appointment"),
            Duration.ofSeconds(10), DataSize.ofMegabytes(1), Optional.of(new RouteRateLimit(2)), false, false);
    private static final TenantRecord PARTNER_A = tenant("partner-a");

    private final RateLayers layers = mock(RateLayers.class);
    private final RateLayer layer = mock(RateLayer.class);
    private final List<String> keys = new ArrayList<>();
    private final GatewayFilterChain chain = exchange -> Mono.empty();

    private static TenantRecord tenant(String slug) {
        return new TenantRecord(slug, Set.of(TenantMode.API_CLIENT), null, List.of(), TenantStatus.ACTIVE,
                OptionalInt.empty(), null);
    }

    @BeforeEach
    void setUp() {
        when(layers.user()).thenReturn(layer);
        when(layers.route(any())).thenReturn(layer);
        when(layer.check(any())).thenAnswer(call -> {
            keys.add(call.getArgument(0));
            return Mono.just(new RateDecision(true, Duration.ZERO, false));
        });
    }

    private static MockServerWebExchange exchange(String userId, TenantRecord tenant) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        exchange.getAttributes().put(GatewayAttributes.ROUTE_TARGET, LIMITED);
        exchange.getAttributes().put(GatewayAttributes.CLIENT_IP, "203.0.113.7");
        if (userId != null) {
            exchange.getAttributes().put(GatewayAttributes.USER_ID, userId);
        }
        if (tenant != null) {
            exchange.getAttributes().put(GatewayAttributes.TENANT, tenant);
        }
        return exchange;
    }

    private void both(MockServerWebExchange exchange) {
        new UserRateLimitFilter(layers, mock(Refusals.class)).filter(exchange, chain).block();
        new RouteRateLimitFilter(layers, mock(Refusals.class)).filter(exchange, chain).block();
    }

    @Test
    void noTenantKeysAreUnchanged() {
        both(exchange("u1", null));

        assertThat(keys).containsExactly("user:u1", "route:appointment:2:u1");
    }

    @Test
    void tenantKeysCarryTheSlug() {
        both(exchange("ref:dr-001", PARTNER_A));

        assertThat(keys).containsExactly("user:partner-a:ref:dr-001", "route:appointment:2:partner-a:ref:dr-001");
    }

    @Test
    void sameRefInTwoTenantsHasTwoBuckets() {
        both(exchange("ref:dr-001", PARTNER_A));
        both(exchange("ref:dr-001", tenant("partner-b")));

        assertThat(keys).doesNotHaveDuplicates().hasSize(4);
    }

    @Test
    void routeKeyWithoutUserIsTheClientIp() {
        new RouteRateLimitFilter(layers, mock(Refusals.class)).filter(exchange(null, null), chain).block();

        assertThat(keys).hasSize(1);
        assertThat(keys.get(0)).startsWith("route:appointment:2:").doesNotContain("partner");
    }
}
