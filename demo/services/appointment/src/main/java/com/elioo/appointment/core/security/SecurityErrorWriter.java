package com.elioo.appointment.core.security;

import java.time.Clock;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.ProblemDetail;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes 401 and 403 in the same envelope as every other error (GUIDE §8, decided: D1): security
 * refuses a request before any handler runs, so GlobalExceptionHandler never sees it.
 */
@Component
@Slf4j
public class SecurityErrorWriter {

    private final Clock clock;
    private final JsonMapper jsonMapper;
    private final String problemBaseUri;

    public SecurityErrorWriter(Clock clock, JsonMapper jsonMapper,
            @Value("${elioo.web.problem-base-uri:https://api.eliooo.org/errors/}") String problemBaseUri) {
        this.clock = clock;
        this.jsonMapper = jsonMapper;
        this.problemBaseUri = problemBaseUri;
    }

    /** Logs WARN with path, status and code (never the query), then writes the envelope. */
    public Mono<Void> write(ServerWebExchange exchange, ErrorCode errorCode) {
        log.warn("Request refused at {}: {} {}", exchange.getRequest().getPath().value(), errorCode.getHttpStatus(),
            errorCode.name());
        return respond(exchange, errorCode);
    }

    /** As {@link #write(ServerWebExchange, ErrorCode)}, with a detail for the body (never logged). */
    public Mono<Void> write(ServerWebExchange exchange, ErrorCode errorCode, String detail) {
        String path = exchange.getRequest().getPath().value();
        log.warn("Request refused at {}: {} {}", path, errorCode.getHttpStatus(), errorCode.name());
        retryAfter(exchange, errorCode);
        return send(exchange, errorCode.getHttpStatus(),
            ProblemDetail.of(errorCode, detail, path, problemBaseUri, Instant.now(clock)));
    }

    /** Writes the envelope only: for a caller that has logged the error itself. */
    public Mono<Void> respond(ServerWebExchange exchange, ErrorCode errorCode) {
        String path = exchange.getRequest().getPath().value();
        retryAfter(exchange, errorCode);
        return send(exchange, errorCode.getHttpStatus(),
            ProblemDetail.of(errorCode, null, path, problemBaseUri, Instant.now(clock)));
    }

    /** A code that says when to try again ({@link ErrorCode#getRetryAfterSeconds()}) puts it in {@code Retry-After}. */
    private static void retryAfter(ServerWebExchange exchange, ErrorCode errorCode) {
        if (errorCode.getRetryAfterSeconds() > 0) {
            exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(errorCode.getRetryAfterSeconds()));
        }
    }

    /**
     * Spring's own status errors keep their status, with code {@code HTTP_<status>} (decided: D1), a
     * status {@link HttpStatus} does not name (a {@code ResponseStatusException} built with
     * {@code HttpStatusCode.valueOf(499)}) included, as on the servlet stack.
     */
    public Mono<Void> respondStatus(ServerWebExchange exchange, int status) {
        HttpStatus known = HttpStatus.resolve(status);
        ProblemDetail problem = ProblemDetail.builder()
            .type(problemBaseUri + "http-" + status)
            .title(known != null ? known.getReasonPhrase() : "HTTP " + status)
            .status(status)
            .instance(exchange.getRequest().getPath().value())
            .code("HTTP_" + status)
            .timestamp(Instant.now(clock))
            .build();
        return send(exchange, status, problem);
    }

    private Mono<Void> send(ServerWebExchange exchange, int status, ProblemDetail problem) {
        ServerHttpResponse response = exchange.getResponse();
        ApiResponse<Void> envelope = ApiResponse.error(problem);
        // An error raised in a filter is written after the request's Reactor context is gone, so the
        // MDC holds no Trace-Id: the response's own header is the request's id (accepted: P42).
        String traceId = response.getHeaders().getFirst(HeaderNames.TRACE_ID);
        if (traceId != null) {
            envelope.getMeta().setRequestId(traceId);
        }
        byte[] body = jsonMapper.writeValueAsBytes(envelope);
        response.setStatusCode(HttpStatusCode.valueOf(status));
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }
}
