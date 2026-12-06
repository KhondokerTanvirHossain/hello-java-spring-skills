package com.elioo.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.filters.HeaderNames;
import com.elioo.gateway.core.security.SecurityErrorWriter;
import com.elioo.gateway.error.Refusals;

import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

class HeaderHygieneFilterTest {

    private final SecurityErrorWriter writer =
            new SecurityErrorWriter(Clock.systemUTC(), JsonMapper.builder().build(), "https://errors.example/");
    private final HeaderHygieneFilter filter = new HeaderHygieneFilter(
            new ClientIpResolver(new EdgeProperties(List.of(), null)), new Refusals(writer));
    private final AtomicReference<HttpHeaders> reachedHeaders = new AtomicReference<>();
    private final AtomicReference<ServerWebExchange> reachedExchange = new AtomicReference<>();
    private final WebFilterChain chain = exchange -> {
        HttpHeaders seen = exchange.getRequest().getHeaders();
        reachedHeaders.set(seen);
        reachedExchange.set(exchange);
        return Mono.empty();
    };

    private MockServerWebExchange run(MockServerHttpRequest.BaseBuilder<?> request) {
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.filter(exchange, chain).block();
        return exchange;
    }

    private MockServerHttpRequest.BaseBuilder<?> post() {
        return MockServerHttpRequest.post("/api/v2/appointment/patient/x");
    }

    @Test
    void idempotencyKeyAccepted() {
        for (String key : new String[] {"a", "k".repeat(255), "AZaz09_-"}) {
            reachedHeaders.set(null);
            run(post().header("Idempotency-Key", key));

            assertThat(reachedHeaders.get()).isNotNull();
            assertThat(reachedHeaders.get().getFirst("Idempotency-Key")).isEqualTo(key);
        }
    }

    @Test
    void idempotencyKeyRefused() {
        refused(post().header("Idempotency-Key", ""));
        refused(post().header("Idempotency-Key", "k".repeat(256)));
        refused(post().header("Idempotency-Key", "a b"));
        refused(post().header("Idempotency-Key", "a", "b"));
    }

    private void refused(MockServerHttpRequest.BaseBuilder<?> request) {
        reachedHeaders.set(null);
        MockServerWebExchange exchange = run(request);

        assertThat(reachedHeaders.get()).as("the chain is not called").isNull();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(400);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("FIELD_INVALID");
        assertThat(exchange.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID))
                .as("Trace-Id is set before the refusal").matches("[0-9a-f]{32}");
    }

    @Test
    void traceIdBecomesClientRequestId() {
        run(post().header("trace-id", "abc-123"));

        assertThat(reachedExchange.get().<String>getAttribute(GatewayAttributes.CLIENT_REQUEST_ID))
                .isEqualTo("abc-123");
        assertThat(reachedHeaders.get().containsHeader("trace-id")).isFalse();
    }

    @Test
    void unsafeTraceIdDropped() {
        run(post().header("trace-id", "abc\ndef"));
        assertThat(reachedExchange.get().<String>getAttribute(GatewayAttributes.CLIENT_REQUEST_ID)).isNull();
        assertThat(reachedHeaders.get().containsHeader("trace-id")).isFalse();

        run(post().header("trace-id", "a".repeat(65)));
        assertThat(reachedExchange.get().<String>getAttribute(GatewayAttributes.CLIENT_REQUEST_ID)).isNull();
        assertThat(reachedHeaders.get().containsHeader("trace-id")).isFalse();
    }

    @Test
    void spoofableHeadersAreRemovedOnBothHosts() {
        for (String host : new String[] {"api.example", "auth.it.example"}) {
            run(post().header("Host", host)
                    .header("x-identity", "evil").header("X-Roles", "admin").header("traceparent", "00-aa-bb-01")
                    .header("tracestate", "a=b").header("baggage", "userId=evil")
                    .header("client-request-id", "forged").header("USERID", "evil").header("userId", "evil2"));

            for (String name : new String[] {"x-identity", "x-roles", "traceparent", "tracestate", "baggage",
                "client-request-id", "userId"}) {
                assertThat(reachedHeaders.get().containsHeader(name)).as(name + " on " + host).isFalse();
            }
        }
    }

    @Test
    void clientIpIsSet() {
        run(post());

        assertThat(reachedExchange.get().<String>getAttribute(GatewayAttributes.CLIENT_IP)).isNotNull();
    }
}
