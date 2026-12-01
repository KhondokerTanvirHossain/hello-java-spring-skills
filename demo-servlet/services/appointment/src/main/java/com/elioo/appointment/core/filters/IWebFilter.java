package com.elioo.appointment.core.filters;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Per-request logging and context (GUIDE §7, P1, decided: D18).
 *
 * <ol>
 *   <li>Takes the client's {@code trace-id} if it is safe ({@link TraceIds}), else makes one, and
 *       returns it in the response header.</li>
 *   <li>Puts {@code Trace-Id}, {@code Method} and {@code Uri} in the MDC for the rest of the
 *       request and removes exactly those keys in {@code finally}. The MDC is thread-local and each
 *       request runs on its own virtual thread, so nothing else is needed.</li>
 *   <li>Logs one request line and one response line at INFO: method, path, header NAMES and
 *       content type; status and duration. Never a header value.</li>
 * </ol>
 *
 * <p>Runs right after Micrometer's {@code ServerHttpObservationFilter}
 * ({@code HIGHEST_PRECEDENCE + 1}), so its own lines carry {@code traceId} and {@code spanId} too.
 * Changed through {@code elioo.web.request-log.*} ({@link RequestLogProperties}), not replaced.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
@RequiredArgsConstructor
@Slf4j
public class IWebFilter extends OncePerRequestFilter {

    private final Clock clock;
    private final RequestLogProperties properties;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long startedAtNanos = System.nanoTime();
        String traceId = TraceIds.acceptOrNew(request.getHeader(HeaderNames.TRACE_ID));
        HttpServletRequest traced = new TracedRequest(request, Map.of(
            HeaderNames.TRACE_ID, traceId,
            HeaderNames.REQUEST_RECEIVED_AT, Instant.now(clock).toString()));
        response.setHeader(HeaderNames.TRACE_ID, traceId);

        String path = request.getRequestURI();
        boolean logged = properties.enabled() && !isSkipped(path);
        MDC.put(MDCKeys.REQUEST_TRACE_ID, traceId);
        MDC.put(MDCKeys.METHOD, request.getMethod());
        MDC.put(MDCKeys.URI, path);
        try {
            if (logged) {
                logRequest(traced, path);
            }
            chain.doFilter(traced, response);
        } finally {
            if (logged) {
                logResponse(response, startedAtNanos);
            }
            MDC.remove(MDCKeys.REQUEST_TRACE_ID);
            MDC.remove(MDCKeys.METHOD);
            MDC.remove(MDCKeys.URI);
        }
    }

    private void logRequest(HttpServletRequest request, String path) {
        log.info("Request received: {} {} headers={} contentType={}",
            request.getMethod(),
            path,
            Collections.list(request.getHeaderNames()),
            request.getContentType());
    }

    private void logResponse(HttpServletResponse response, long startedAtNanos) {
        log.info("Response sent: {} in {} ms",
            HttpStatusCode.valueOf(response.getStatus()),
            (System.nanoTime() - startedAtNanos) / 1_000_000);
    }

    private boolean isSkipped(String path) {
        return properties.skipPaths().stream().anyMatch(path::startsWith);
    }

    /** The request as the rest of the chain sees it: the accepted trace id, the received-at time. */
    private static final class TracedRequest extends HttpServletRequestWrapper {

        private final Map<String, String> added;

        TracedRequest(HttpServletRequest request, Map<String, String> added) {
            super(request);
            this.added = added;
        }

        @Override
        public String getHeader(String name) {
            String value = added.get(name.toLowerCase(Locale.ROOT));
            return value != null ? value : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            String value = added.get(name.toLowerCase(Locale.ROOT));
            return value != null ? Collections.enumeration(List.of(value)) : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new LinkedHashSet<>(Collections.list(super.getHeaderNames()));
            names.addAll(added.keySet());
            return Collections.enumeration(names);
        }
    }
}
