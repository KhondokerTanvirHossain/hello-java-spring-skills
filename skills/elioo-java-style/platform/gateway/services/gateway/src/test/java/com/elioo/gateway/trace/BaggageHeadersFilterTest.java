package com.elioo.gateway.trace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.elioo.gateway.edge.GatewayAttributes;

class BaggageHeadersFilterTest {

    private final BaggageHeadersFilter filter = new BaggageHeadersFilter();

    private MockServerWebExchange exchange(String userId) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        if (userId != null) {
            exchange.getAttributes().put(GatewayAttributes.USER_ID, userId);
        }
        return exchange;
    }

    @Test
    void writesTheCallerReplacingAnyValue() {
        HttpHeaders input = new HttpHeaders();
        input.add("Baggage", "userId=evil");
        input.add("X-Other", "kept");

        HttpHeaders out = filter.filter(input, exchange("abc/123"));

        assertThat(out.get("baggage")).containsExactly("userId=abc%2F123");
        assertThat(out.getFirst("X-Other")).isEqualTo("kept");
    }

    @Test
    void writesNothingWithoutACaller() {
        HttpHeaders input = new HttpHeaders();
        input.add("baggage", "userId=evil");

        assertThat(filter.filter(input, exchange(null)).containsHeader("baggage")).isFalse();
    }

    @Test
    void appliesToRequestsOnly() {
        assertThat(filter.supports(HttpHeadersFilter.Type.REQUEST)).isTrue();
        assertThat(filter.supports(HttpHeadersFilter.Type.RESPONSE)).isFalse();
    }
}
