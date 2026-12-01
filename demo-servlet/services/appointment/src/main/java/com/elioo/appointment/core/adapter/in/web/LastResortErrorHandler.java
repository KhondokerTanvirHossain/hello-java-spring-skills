package com.elioo.appointment.core.adapter.in.web;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The last stop for an error raised outside every handler, in a filter (GUIDE §8, decided: D1, D17).
 * A filter right inside {@code IWebFilter}, around every other filter (security included): an
 * exception that escapes them would otherwise reach the servlet container, which logs it a second
 * time and forwards to Boot's error page, with its own body. Here: the envelope, written by
 * {@link SecurityErrorWriter} as on the reactive stack, and a log line with the path only, never
 * the query, carrying the request's MDC; the stack trace keeps its message (D17 amended 2026-11-24).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
@RequiredArgsConstructor
@Slf4j
public class LastResortErrorHandler extends OncePerRequestFilter {

    private final SecurityErrorWriter writer;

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
            writer.respond(request, response, appException.getErrorCode());
            return;
        }
        if (ex instanceof ErrorResponse errorResponse) {
            int status = errorResponse.getStatusCode().value();
            log.warn("Request refused at {}: {}", path, status);
            writer.respondStatus(request, response, status);
            return;
        }
        log.error("Unhandled error outside a handler at {}: {}", path, ErrorCodes.of(ex), ex);
        writer.respond(request, response, ErrorCode.INTERNAL_ERROR);
    }
}
