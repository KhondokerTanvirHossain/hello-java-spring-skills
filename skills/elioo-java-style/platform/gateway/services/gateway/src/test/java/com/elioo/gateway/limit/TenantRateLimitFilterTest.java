package com.elioo.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.limit.LimitProperties.Rate;
import com.elioo.gateway.tenant.TenantMode;
import com.elioo.gateway.tenant.TenantRecord;
import com.elioo.gateway.tenant.TenantStatus;

import reactor.core.publisher.Mono;

/** The tenant layer's bucket for a tenant's own {@code requestsPerSecond}: n a second, a burst of 2n that fits an int. */
class TenantRateLimitFilterTest {

    private final RateLayers layers = mock(RateLayers.class);
    private final RateLayer layer = mock(RateLayer.class);
    private final List<Rate> rates = new ArrayList<>();
    private final GatewayFilterChain chain = exchange -> Mono.empty();
    private final TenantRateLimitFilter filter = new TenantRateLimitFilter(layers, mock(Refusals.class),
            new LimitProperties(null, null, null, null));

    @BeforeEach
    void setUp() {
        when(layers.tenant(any())).thenAnswer(call -> {
            rates.add(call.getArgument(0));
            return layer;
        });
        when(layer.check(any())).thenReturn(Mono.just(new RateDecision(true, Duration.ZERO, false)));
    }

    private void request(OptionalInt requestsPerSecond) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        exchange.getAttributes().put(GatewayAttributes.TENANT, new TenantRecord("acme", Set.of(TenantMode.REALM), null,
                List.of(), TenantStatus.ACTIVE, requestsPerSecond, null));
        filter.filter(exchange, chain).block(Duration.ofSeconds(2));
    }

    @Test
    void theTenantsOwnRateWithABurstOfTwice() {
        request(OptionalInt.of(50));

        assertThat(rates).containsExactly(new Rate(50, 100, 1));
    }

    /** The registry's schema sets no upper bound: 2n would overflow, and every request of the tenant was a 500. */
    @Test
    void aRateWhoseDoubleOverflowsKeepsTheLargestBurst() {
        request(OptionalInt.of(Integer.MAX_VALUE));
        request(OptionalInt.of(1_073_741_824));

        assertThat(rates).containsExactly(new Rate(Integer.MAX_VALUE, Integer.MAX_VALUE, 1),
                new Rate(1_073_741_824, Integer.MAX_VALUE, 1));
    }

    @Test
    void withoutARateOfItsOwnTheConfiguredOne() {
        request(OptionalInt.empty());

        assertThat(rates).containsExactly(new Rate(100, 200, 1));
    }
}
