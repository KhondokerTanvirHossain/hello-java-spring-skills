package com.elioo.appointment.core.security;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.ProblemDetail;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes 401 and 403 in the same envelope as every other error (GUIDE §8, decided: D1): security
 * refuses a request before any handler runs, so GlobalExceptionHandler never sees it. The
 * last-resort handler for filter errors writes through it too. The path is
 * {@code getRequestURI()}: never the query.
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
    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode errorCode) throws IOException {
        log.warn("Request refused at {}: {} {}", request.getRequestURI(), errorCode.getHttpStatus(), errorCode.name());
        respond(request, response, errorCode);
    }

    /** As {@link #write(HttpServletRequest, HttpServletResponse, ErrorCode)}, with a detail for the body (never logged). */
    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode errorCode, String detail)
            throws IOException {
        log.warn("Request refused at {}: {} {}", request.getRequestURI(), errorCode.getHttpStatus(), errorCode.name());
        retryAfter(response, errorCode);
        send(response, ProblemDetail.of(errorCode, detail, request.getRequestURI(), problemBaseUri, Instant.now(clock)));
    }

    /** Writes the envelope only: for a caller that has logged the error itself. */
    public void respond(HttpServletRequest request, HttpServletResponse response, ErrorCode errorCode) throws IOException {
        retryAfter(response, errorCode);
        send(response, ProblemDetail.of(errorCode, null, request.getRequestURI(), problemBaseUri, Instant.now(clock)));
    }

    /** A code that says when to try again ({@link ErrorCode#getRetryAfterSeconds()}) puts it in {@code Retry-After}. */
    private static void retryAfter(HttpServletResponse response, ErrorCode errorCode) {
        if (errorCode.getRetryAfterSeconds() > 0) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(errorCode.getRetryAfterSeconds()));
        }
    }

    /** Spring's own status errors keep their status, with code {@code HTTP_<status>} (decided: D1). */
    public void respondStatus(HttpServletRequest request, HttpServletResponse response, int status) throws IOException {
        send(response, statusProblem(status, request.getRequestURI()));
    }

    /**
     * A request Spring Security's firewall refused before any chain ran (a {@code ;} parameter, a
     * {@code //} or an encoded slash in the path): 400 {@code HTTP_400}, as on the reactive stack.
     * Neither the log line nor the body carries the path: it holds what the firewall refused.
     */
    public void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        log.warn("Request rejected by the firewall: {} 400", request.getMethod());
        send(response, statusProblem(HttpStatus.BAD_REQUEST.value(), null));
    }

    private ProblemDetail statusProblem(int status, String instance) {
        HttpStatus known = HttpStatus.resolve(status);
        return ProblemDetail.builder()
            .type(problemBaseUri + "http-" + status)
            .title(known != null ? known.getReasonPhrase() : "HTTP " + status)
            .status(status)
            .instance(instance)
            .code("HTTP_" + status)
            .timestamp(Instant.now(clock))
            .build();
    }

    /** Replaces whatever the response has buffered, so the envelope is the whole body. */
    private void send(HttpServletResponse response, ProblemDetail problem) throws IOException {
        byte[] body = jsonMapper.writeValueAsBytes(ApiResponse.error(problem));
        response.resetBuffer();
        response.setStatus(problem.getStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.flushBuffer();
    }
}
