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
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Per-request logging and context (GUIDE §7, P1, decided: D18; accepted: P42).
 *
 * <ol>
 *   <li>{@code Trace-Id} is the current span's W3C trace id: the caller's, continued from its
 *       {@code traceparent}, or a new trace's. With no current span (no tracer, as in a slice test)
 *       it is a new random id ({@link TraceIds#w3cOrNew}). It is returned in the response header.</li>
 *   <li>A client's own id, {@code client-request-id} or else a bare {@code trace-id}, is kept only if
 *       it is safe ({@link TraceIds#clientRequestId}) and goes into the MDC as
 *       {@code client-request-id}; it is never the trace id. No {@code trace-id} header is added to
 *       the request.</li>
 *   <li>Puts {@code Trace-Id}, {@code client-request-id}, {@code Method} and {@code Uri} in the MDC
 *       for the rest of the request and removes exactly those keys in {@code finally}. The MDC is
 *       thread-local and each request runs on its own virtual thread, so nothing else is needed.</li>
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
    private final ObjectProvider<Tracer> tracer;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long startedAtNanos = System.nanoTime();
        String traceId = TraceIds.w3cOrNew(currentTraceId());
        Optional<String> clientRequestId = clientRequestId(request);
        HttpServletRequest traced = new TracedRequest(request, Map.of(
            HeaderNames.REQUEST_RECEIVED_AT, Instant.now(clock).toString()));
        response.setHeader(HeaderNames.TRACE_ID, traceId);

        String path = request.getRequestURI();
        boolean logged = properties.enabled() && !isSkipped(path);
        MDC.put(MDCKeys.REQUEST_TRACE_ID, traceId);
        clientRequestId.ifPresent(id -> MDC.put(MDCKeys.CLIENT_REQUEST_ID, id));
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
            MDC.remove(MDCKeys.CLIENT_REQUEST_ID);
            MDC.remove(MDCKeys.METHOD);
            MDC.remove(MDCKeys.URI);
        }
    }

    /** The current span's trace id; null with no tracer or no current span. */
    private String currentTraceId() {
        Tracer current = tracer.getIfAvailable();
        Span span = current == null ? null : current.currentSpan();
        return span == null ? null : span.context().traceId();
    }

    /** client-request-id, else a bare trace-id: only if it is safe to log. */
    private static Optional<String> clientRequestId(HttpServletRequest request) {
        String clientRequestId = request.getHeader(HeaderNames.CLIENT_REQUEST_ID);
        return TraceIds.clientRequestId(clientRequestId != null ? clientRequestId : request.getHeader(HeaderNames.TRACE_ID));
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

    /** The request as the rest of the chain sees it: with the received-at time. */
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
