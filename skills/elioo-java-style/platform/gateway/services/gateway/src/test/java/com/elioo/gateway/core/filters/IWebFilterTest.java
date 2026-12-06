package com.elioo.gateway.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

@ExtendWith(OutputCaptureExtension.class)
class IWebFilterTest {

    private final IWebFilter filter = new IWebFilter();

    private static long accessLines(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("access method=")).count();
    }

    @Test
    void errorAfterTheResponseCommittedIsLoggedOnceWithTheStatusSent(CapturedOutput output) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x/12345"));
        WebFilterChain chain = e -> {
            e.getResponse().setStatusCode(HttpStatus.OK);
            return e.getResponse().setComplete().then(Mono.error(new IllegalStateException("body broke")));
        };

        filter.filter(exchange, chain).onErrorResume(error -> Mono.empty()).block();

        assertThat(exchange.getResponse().isCommitted()).isTrue();
        assertThat(accessLines(output)).isEqualTo(1);
        assertThat(output.getAll()).contains("status=200").contains("path=/x/{id}");
    }

    @Test
    void errorBeforeTheCommitIsLoggedOnceWhenTheHandlerAnswers(CapturedOutput output) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        WebFilterChain chain = e -> Mono.error(new IllegalStateException("refused"));

        filter.filter(exchange, chain)
                .onErrorResume(error -> {
                    exchange.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
                    return exchange.getResponse().setComplete();
                }).block();

        assertThat(accessLines(output)).isEqualTo(1);
        assertThat(output.getAll()).contains("status=502");
    }
}
