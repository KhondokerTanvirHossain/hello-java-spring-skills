package com.elioo.gateway.error;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.springframework.core.annotation.Order;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;

import com.elioo.gateway.auth.AuthServerUnavailableException;
import com.elioo.gateway.core.validation.ErrorCode;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.lettuce.core.RedisException;
import io.netty.channel.ConnectTimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Maps what a proxied call, the gateway's own Redis calls and its calls to the auth server's token
 * endpoint throw to the envelope. Ahead of the kit's last-resort handler, which takes anything not
 * listed here. A committed response cannot be rewritten, so the error passes on.
 */
@Slf4j
@Component
@Order(-3)
@RequiredArgsConstructor
public class GatewayErrorHandler implements WebExceptionHandler {

    private static final Duration RETRY_AFTER = Duration.ofSeconds(10);

    private final Refusals refusals;

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(ex);
        }
        for (Throwable t = ex; t != null; t = next(t)) {
            Mono<Void> answer = answer(exchange, t);
            if (answer != null) {
                return answer;
            }
        }
        return Mono.error(ex);
    }

    private Mono<Void> answer(ServerWebExchange exchange, Throwable t) {
        if (t instanceof BodyTooLargeException) {
            return refusals.refuse(exchange, ErrorCode.PAYLOAD_TOO_LARGE);
        }
        // The auth server's token endpoint gave no answer (at the sign-in callback): 503, never 401 or 502.
        if (t instanceof AuthServerUnavailableException) {
            log.error("The auth server could not be used: {}", t.toString());
            return refusals.refuse(exchange, ErrorCode.DOWNSTREAM_UNAVAILABLE, RETRY_AFTER);
        }
        if (t instanceof CallNotPermittedException) {
            return refusals.refuse(exchange, ErrorCode.SERVICE_UNAVAILABLE, RETRY_AFTER);
        }
        if (t instanceof TimeoutException
                || t instanceof ResponseStatusException rse && rse.getStatusCode().isSameCodeAs(HttpStatus.GATEWAY_TIMEOUT)) {
            return refusals.refuse(exchange, ErrorCode.UPSTREAM_TIMEOUT);
        }
        if (t instanceof ConnectException || t instanceof ConnectTimeoutException || t instanceof UnknownHostException) {
            return refusals.refuse(exchange, ErrorCode.UPSTREAM_UNREACHABLE);
        }
        // Lettuce's own RedisException too: Spring Session's reactive repository does not translate it.
        if (t instanceof RedisConnectionFailureException || t instanceof QueryTimeoutException
                || t instanceof RedisSystemException || t instanceof RedisException) {
            return refusals.refuse(exchange, ErrorCode.DOWNSTREAM_UNAVAILABLE, RETRY_AFTER);
        }
        return null;
    }

    private static Throwable next(Throwable t) {
        Throwable cause = t.getCause();
        return cause == t ? null : cause;
    }
}
