package com.elioo.appointment.core.flags;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpMethod;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.security.CallerArgumentResolver;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.validation.ErrorCode;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * The route gate's decision on a matched controller route, servlet stack (P41, spec §4).
 *
 * <ul>
 *   <li>Switched off (a released route, its flag off for the caller): answered here, 503
 *       {@code FEATURE_DISABLED} in the envelope, naming neither the flag nor the route, with one
 *       WARN line (decision, flag, pattern, trace id; never a request value) and nothing else
 *       logged. A CORS preflight to it is answered as usual.</li>
 *   <li>Unreleased and not on: {@link FeatureGateMapping} normally never matches such a route.
 *       If one gets here anyway (its flag changed since matching, or an {@code @Unreleased} method
 *       matched by another mapping, without {@link FeatureGateMapping}'s record of it in this
 *       dispatch), it raises the {@link NoResourceFoundException} a route that does not exist
 *       raises.</li>
 * </ul>
 *
 * <p>A {@code HandlerInterceptor}: it runs inside the {@code DispatcherServlet}, so after the
 * security chain, and after handler mapping. It decides on the requests {@link FeatureGateMapping}
 * matched, by the flag it recorded; any other handler without {@code @Unreleased} (actuator's,
 * static resources) passes. The check is an in-memory lookup: no I/O and no contended lock
 * (the OpenFeature SDK takes a read lock that only its startup and shutdown ever contend).
 */
@Slf4j
public class FeatureGateInterceptor implements HandlerInterceptor {

    private final Client flags;
    private final SecurityErrorWriter errorWriter;

    public FeatureGateInterceptor(Client flags, SecurityErrorWriter errorWriter) {
        this.flags = flags;
        this.errorWriter = errorWriter;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException, NoResourceFoundException {
        // An async re-dispatch continues a request the gate already let through.
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }
        // A CORS preflight is answered as usual (the reactive gate's rule): a switched-off route
        // refuses the request itself, in the envelope, not the browser's question about it. An
        // unreleased route never gets here: FeatureGateMapping does not match it for a preflight.
        if (CorsUtils.isPreFlightRequest(request)) {
            return true;
        }
        String flag = FeatureGateMapping.routeFlagFor(request, handler);
        if (flag == null) {
            if (handler instanceof HandlerMethod method && method.hasMethodAnnotation(Unreleased.class)) {
                log.debug("Unreleased route matched without the gate's mapping, hidden: handler={}", method);
                throw missing(request);
            }
            return true;
        }
        boolean unreleased = Boolean.TRUE.equals(request.getAttribute(FeatureGateMapping.ROUTE_UNRELEASED));
        RouteDecision decision = RouteGateRule.decide(flags, flag, unreleased, CallerArgumentResolver.currentOrNull());
        if (decision == RouteDecision.ALLOW) {
            return true;
        }
        if (decision == RouteDecision.UNRELEASED) {
            log.debug("Unreleased route hidden: flag={}", flag);
            throw missing(request);
        }
        log.warn("Route refused: decision={}, flag={}, pattern={}, traceId={}", decision, flag,
                request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
                response.getHeader(HeaderNames.TRACE_ID));
        errorWriter.respond(request, response, ErrorCode.FEATURE_DISABLED);
        return false;
    }

    /** What a route that does not exist raises. */
    private static NoResourceFoundException missing(HttpServletRequest request) {
        return new NoResourceFoundException(HttpMethod.valueOf(request.getMethod()), request.getRequestURI(),
                request.getRequestURI());
    }
}
