package com.elioo.gateway.trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.elioo.gateway.edge.GatewayAttributes;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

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

    /**
     * The services read the header with OpenTelemetry's W3C baggage decoder (UserIdBaggage), which keeps a {@code +}
     * as it is: a space must be {@code %20}, and every subject must come back exactly as the gateway sent it.
     */
    @Test
    void theServicesDecoderReadsBackTheExactSubject() {
        for (String sub : List.of("a b", "a+b", "ref:dr 001", "ü/x,y;z=1", "~*'")) {
            String header = filter.filter(new HttpHeaders(), exchange(sub)).getFirst("baggage");

            assertThat(header).doesNotContain("+").doesNotContain(" ");
            assertThat(decodedUserId(header)).as(sub).isEqualTo(sub);
        }
        assertThat(filter.filter(new HttpHeaders(), exchange("a b")).getFirst("baggage")).isEqualTo("userId=a%20b");
    }

    private static String decodedUserId(String header) {
        TextMapGetter<String> getter = new TextMapGetter<>() {
            @Override
            public Iterable<String> keys(String carrier) {
                return List.of("baggage");
            }

            @Override
            public String get(String carrier, String key) {
                return "baggage".equals(key) ? carrier : null;
            }
        };
        Context extracted = W3CBaggagePropagator.getInstance().extract(Context.root(), header, getter);
        return Baggage.fromContext(extracted).getEntryValue("userId");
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
