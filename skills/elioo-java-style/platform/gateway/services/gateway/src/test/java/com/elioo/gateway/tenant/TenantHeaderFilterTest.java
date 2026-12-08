package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.edge.GatewayAttributes;

import reactor.core.publisher.Mono;

class TenantHeaderFilterTest {

    private final TenantHeaderFilter filter = new TenantHeaderFilter();
    private final AtomicReference<ServerHttpRequest> reached = new AtomicReference<>();
    private final WebFilterChain chain = exchange -> {
        reached.set(exchange.getRequest());
        return Mono.empty();
    };

    private MockServerWebExchange run(MockServerHttpRequest.BaseBuilder<?> request) {
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        filter.filter(exchange, chain).block();
        return exchange;
    }

    @Test
    void everyStrippedNameIsRemoved() {
        for (String name : TenantHeaders.STRIPPED) {
            for (String spelled : List.of(name, name.toLowerCase(java.util.Locale.ROOT),
                    name.toUpperCase(java.util.Locale.ROOT))) {
                reached.set(null);
                run(MockServerHttpRequest.get("/api/v1/a/b/c").header(spelled, "x").header("Accept", "text/plain"));

                assertThat(reached.get()).as(spelled).isNotNull();
                assertThat(reached.get().getHeaders().containsHeader(spelled)).as(spelled).isFalse();
                assertThat(reached.get().getHeaders().getFirst("Accept")).isEqualTo("text/plain");
            }
        }
    }

    @Test
    void subjectRefValuesKeptAsAttribute() {
        MockServerWebExchange exchange = run(MockServerHttpRequest.get("/api/v1/a/b/c")
                .header("X-Subject-Ref", "one").header("x-subject-ref", "two"));

        assertThat(exchange.<List<String>>getAttribute(GatewayAttributes.SUBJECT_REFS)).containsExactly("one", "two");
        assertThat(reached.get().getHeaders().containsHeader("X-Subject-Ref")).isFalse();
    }

    @Test
    void noSubjectRefGivesEmptyList() {
        MockServerWebExchange exchange = run(MockServerHttpRequest.get("/api/v1/a/b/c"));

        assertThat(exchange.<List<String>>getAttribute(GatewayAttributes.SUBJECT_REFS)).isEmpty();
    }
}
