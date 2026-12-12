package com.elioo.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;

import com.elioo.gateway.auth.AuthServerUnavailableException;
import com.elioo.gateway.core.filters.HeaderNames;
import com.elioo.gateway.core.security.SecurityErrorWriter;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import io.netty.channel.ConnectTimeoutException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GatewayErrorHandlerTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    private final JsonMapper mapper = JsonMapper.builder().build();
    private GatewayErrorHandler handler;
    private MockServerWebExchange exchange;

    @BeforeEach
    void setUp() {
        SecurityErrorWriter writer = new SecurityErrorWriter(Clock.systemUTC(), mapper, "https://errors.example/");
        handler = new GatewayErrorHandler(new Refusals(writer));
        exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/appointment/patient/x"));
        // the trace filter sets Trace-Id on every response before anything can refuse (Task 4)
        exchange.getResponse().getHeaders().set(HeaderNames.TRACE_ID, TRACE_ID);
    }

    private JsonNode answer(Throwable ex, HttpStatus status, String code, String retryAfter) throws Exception {
        handler.handle(exchange, ex).block();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(status);
        assertThat(exchange.getResponse().getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo(retryAfter);
        JsonNode body = mapper.readTree(exchange.getResponse().getBodyAsString().block());
        assertThat(body.at("/error/code").asString()).isEqualTo(code);
        // the id is the trace id the response already carries, not merely some id
        assertThat(body.at("/meta/requestId").asString()).isEqualTo(TRACE_ID);
        return body;
    }

    @Nested
    class Mapping {

        @Test
        void bodyTooLarge() throws Exception {
            answer(new BodyTooLargeException(1024), HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", null);
        }

        @Test
        void openBreaker() throws Exception {
            CircuitBreaker breaker = CircuitBreaker.ofDefaults("appointment");
            breaker.transitionToOpenState();
            answer(CallNotPermittedException.createCallNotPermittedException(breaker),
                    HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "10");
        }

        /** The shape NettyRoutingFilter raises when a route's response timeout passes. */
        @Test
        void gatewayTimeoutWithTimeoutCause() throws Exception {
            answer(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "x",
                    new org.springframework.cloud.gateway.support.TimeoutException("x")),
                    HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", null);
        }

        @Test
        void bareTimeout() throws Exception {
            answer(new TimeoutException("x"), HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", null);
        }

        @Test
        void connectException() throws Exception {
            answer(new ConnectException("refused"), HttpStatus.BAD_GATEWAY, "UPSTREAM_UNREACHABLE", null);
        }

        @Test
        void nettyConnectTimeoutInACauseChain() throws Exception {
            answer(new IllegalStateException("wrapped", new ConnectTimeoutException("slow")),
                    HttpStatus.BAD_GATEWAY, "UPSTREAM_UNREACHABLE", null);
        }

        @Test
        void unknownHost() throws Exception {
            answer(new UnknownHostException("nope"), HttpStatus.BAD_GATEWAY, "UPSTREAM_UNREACHABLE", null);
        }

        @Test
        void redisConnectionFailure() throws Exception {
            answer(new RedisConnectionFailureException("down"),
                    HttpStatus.SERVICE_UNAVAILABLE, "DOWNSTREAM_UNAVAILABLE", "10");
        }

        @Test
        void redisQueryTimeout() throws Exception {
            answer(new QueryTimeoutException("slow"), HttpStatus.SERVICE_UNAVAILABLE, "DOWNSTREAM_UNAVAILABLE", "10");
        }

        @Test
        void redisSystemException() throws Exception {
            answer(new RedisSystemException("odd", new RuntimeException()),
                    HttpStatus.SERVICE_UNAVAILABLE, "DOWNSTREAM_UNAVAILABLE", "10");
        }

        /** Spring Session's reactive repository passes Lettuce's own errors on untranslated. */
        /** The token endpoint gave no answer at the sign-in callback; its connect error inside never makes it 502. */
        @Test
        void authServerUnavailable() throws Exception {
            answer(new AuthServerUnavailableException("token endpoint not reachable", new ConnectException("refused")),
                    HttpStatus.SERVICE_UNAVAILABLE, "DOWNSTREAM_UNAVAILABLE", "10");
        }

        @Test
        void lettuceCommandTimeout() throws Exception {
            answer(new RedisCommandTimeoutException("HGETALL"), HttpStatus.SERVICE_UNAVAILABLE, "DOWNSTREAM_UNAVAILABLE", "10");
        }

        @Test
        void lettuceConnectionRefused() throws Exception {
            answer(new RedisConnectionException("refused"), HttpStatus.SERVICE_UNAVAILABLE, "DOWNSTREAM_UNAVAILABLE", "10");
        }
    }

    @Test
    void committedResponsePassesTheErrorOn() {
        exchange.getResponse().setComplete().block();
        RuntimeException ex = new BodyTooLargeException(1);
        assertThatThrownBy(() -> handler.handle(exchange, ex).block()).isSameAs(ex);
    }

    @Test
    void unknownExceptionFallsThrough() {
        IllegalStateException ex = new IllegalStateException("boom");
        Mono<Void> result = handler.handle(exchange, ex);
        assertThatThrownBy(result::block).isSameAs(ex);
        assertThat(exchange.getResponse().isCommitted()).isFalse();
    }

    @Test
    void retryAfterIsAtLeastOneSecond() {
        new Refusals(new SecurityErrorWriter(Clock.systemUTC(), mapper, "https://errors.example/"))
                .refuse(exchange, com.elioo.gateway.core.validation.ErrorCode.RATE_LIMITED,
                        java.time.Duration.ofMillis(200)).block();
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }
}
