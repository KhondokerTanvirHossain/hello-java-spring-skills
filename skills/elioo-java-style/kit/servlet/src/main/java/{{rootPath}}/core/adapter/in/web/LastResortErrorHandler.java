package {{root}}.core.adapter.in.web;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import {{root}}.core.response.ApiResponse;
import {{root}}.core.response.ProblemDetail;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * The last stop for an error raised outside every handler, in a filter (GUIDE §8, decided: D1, D17).
 * A filter right inside {@code IWebFilter}, around every other filter (security included): an
 * exception that escapes them would otherwise reach the servlet container, which logs it a second
 * time and forwards to Boot's error page, with its own body. Here: the envelope, and a log line with
 * the path only, never the query, carrying the request's MDC; the stack trace keeps its message
 * (D17 amended 2026-11-24).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
@Slf4j
public class LastResortErrorHandler extends OncePerRequestFilter {

    private final Clock clock;
    private final JsonMapper jsonMapper;
    private final String problemBaseUri;

    public LastResortErrorHandler(Clock clock, JsonMapper jsonMapper,
            @Value("${elioo.web.problem-base-uri:https://api.eliooo.org/errors/}") String problemBaseUri) {
        this.clock = clock;
        this.jsonMapper = jsonMapper;
        this.problemBaseUri = problemBaseUri;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (Exception ex) {
            if (response.isCommitted()) {
                throw ex;
            }
            handle(request, response, ex);
        }
    }

    private void handle(HttpServletRequest request, HttpServletResponse response, Exception ex) throws IOException {
        String path = request.getRequestURI();
        if (ex instanceof AppException appException) {
            int status = appException.getHttpStatus();
            if (status >= 500) {
                log.error("Application error at {}: {} {}", path, status, appException.getErrorCode().name());
            } else {
                log.warn("Application error at {}: {} {}", path, status, appException.getErrorCode().name());
            }
            send(response, ProblemDetail.of(appException.getErrorCode(), null, path, problemBaseUri, Instant.now(clock)));
            return;
        }
        if (ex instanceof ErrorResponse errorResponse) {
            int status = errorResponse.getStatusCode().value();
            log.warn("Request refused at {}: {}", path, status);
            send(response, ProblemDetail.builder()
                .type(problemBaseUri + "http-" + status)
                .title(HttpStatus.valueOf(status).getReasonPhrase())
                .status(status)
                .instance(path)
                .code("HTTP_" + status)
                .timestamp(Instant.now(clock))
                .build());
            return;
        }
        log.error("Unhandled error outside a handler at {}: {}", path, ErrorCodes.of(ex), ex);
        send(response, ProblemDetail.of(ErrorCode.INTERNAL_ERROR, null, path, problemBaseUri, Instant.now(clock)));
    }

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
