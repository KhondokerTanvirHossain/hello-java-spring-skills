package com.elioo.gateway.error;

import java.time.Duration;

import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.security.SecurityErrorWriter;
import com.elioo.gateway.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Every refusal the gateway makes itself, written in the envelope (GUIDE §8, decided: D1). */
@Component
@RequiredArgsConstructor
public class Refusals {

    private final SecurityErrorWriter writer;

    /** Logs WARN, then writes the envelope. */
    public Mono<Void> refuse(ServerWebExchange exchange, ErrorCode code) {
        return writer.write(exchange, code);
    }

    /** As {@link #refuse(ServerWebExchange, ErrorCode)}, with Retry-After in whole seconds, at least 1. */
    public Mono<Void> refuse(ServerWebExchange exchange, ErrorCode code, Duration retryAfter) {
        long seconds = Math.max(1, (retryAfter.toMillis() + 999) / 1000);
        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
        return writer.write(exchange, code);
    }
}
