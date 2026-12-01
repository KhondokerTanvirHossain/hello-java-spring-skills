package {{root}}.core.flags;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.security.CallerArgumentResolver;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * The route gate, servlet stack (P41, spec §4): decides each controller route by its flag
 * {@code route.<METHOD>.<pattern>} through {@link RouteGateRule}.
 *
 * <p>A {@code HandlerInterceptor}, so it runs inside the {@code DispatcherServlet}: after the
 * security chain (filters, before the servlet: a request without a token is already 401, exactly
 * like one to a route that does not exist) and after handler mapping (the matched pattern and the
 * {@link HandlerMethod} are known). Only controller routes are gated; static resources and
 * Spring's own handlers pass.
 *
 * <ul>
 *   <li>Unreleased: throws the {@link NoResourceFoundException} a route that does not exist raises,
 *       so GlobalExceptionHandler writes the same 404 {@code HTTP_404}.</li>
 *   <li>Switched off: {@code AppException(FEATURE_DISABLED)}, 503.</li>
 * </ul>
 * Each refusal logs one WARN line: the decision, flag, pattern and trace id, never a request value.
 * The check is an in-memory lookup.
 */
@Slf4j
public class FeatureGateInterceptor implements HandlerInterceptor {

    private final Client flags;

    public FeatureGateInterceptor(Client flags) {
        this.flags = flags;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws NoResourceFoundException {
        // An async re-dispatch continues a request the gate already let through.
        if (!(handler instanceof HandlerMethod method) || request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }
        boolean unreleased = method.hasMethodAnnotation(Unreleased.class);
        String pattern = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        String flag = RouteGateRule.routeFlag(request.getMethod(), pattern);
        RouteDecision decision = RouteGateRule.decide(flags, flag, unreleased, CallerArgumentResolver.currentOrNull());
        if (decision == RouteDecision.ALLOW) {
            return true;
        }
        log.warn("Route refused: decision={}, flag={}, pattern={}, traceId={}", decision, flag, pattern,
                response.getHeader(HeaderNames.TRACE_ID));
        if (decision == RouteDecision.UNRELEASED) {
            throw new NoResourceFoundException(HttpMethod.valueOf(request.getMethod()), request.getRequestURI(),
                    request.getRequestURI());
        }
        throw new AppException(ErrorCode.FEATURE_DISABLED, flag);
    }
}
