package {{root}}.core.flags;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.condition.CompositeRequestCondition;
import org.springframework.web.servlet.mvc.condition.PathPatternsRequestCondition;
import org.springframework.web.servlet.mvc.condition.RequestCondition;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import {{root}}.core.security.Caller;
import {{root}}.core.security.CallerArgumentResolver;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * The controllers' handler mapping, with the route gate's two hooks (P41, spec §4). Supplied to
 * Spring MVC through {@code WebMvcRegistrations} ({@link FeatureFlagsConfig}).
 *
 * <ul>
 *   <li>An {@code @Unreleased} route carries an {@link UnreleasedCondition}: it matches only when
 *       its flag is on for the caller. Otherwise the route is not there for this request, for
 *       matching and for Spring's 405, {@code OPTIONS} and {@code Allow} answers alike, so the
 *       request gets exactly what a route that does not exist gets.</li>
 *   <li>A released route: the match records its flag in {@link #ROUTE_FLAG}, for
 *       {@link FeatureGateInterceptor} to decide. The method is the matched mapping's, so a
 *       {@code HEAD} served by a {@code GET} mapping is the {@code GET} route's flag.</li>
 * </ul>
 * Only this mapping's routes are gated: actuator's and Spring's own handlers never carry a flag.
 * The security chain has run before any of this: mapping happens in the {@code DispatcherServlet}.
 */
@Slf4j
public class FeatureGateMapping extends RequestMappingHandlerMapping {

    /** Request attribute: the matched released route's flag, {@code route.<METHOD>.<pattern>}. */
    public static final String ROUTE_FLAG = FeatureGateMapping.class.getName() + ".routeFlag";

    private final Client flags;

    public FeatureGateMapping(Client flags) {
        this.flags = flags;
    }

    @Override
    protected RequestMappingInfo getMappingForMethod(Method method, Class<?> handlerType) {
        RequestMappingInfo info = super.getMappingForMethod(method, handlerType);
        if (info == null || !AnnotatedElementUtils.hasAnnotation(method, Unreleased.class)) {
            return info;
        }
        RequestCondition<?> existing = info.getCustomCondition();
        UnreleasedCondition unreleased = new UnreleasedCondition(info, flags);
        return info.addCustomCondition(existing == null ? unreleased
                : new CompositeRequestCondition(existing, unreleased));
    }

    @Override
    protected void handleMatch(RequestMappingInfo info, String lookupPath, HttpServletRequest request) {
        super.handleMatch(info, lookupPath, request);
        if (unreleasedConditionOf(info) != null) {
            return;
        }
        String pattern = firstPattern(info);
        if (pattern != null) {
            request.setAttribute(ROUTE_FLAG, RouteGateRule.routeFlag(matchedMethod(info, request), pattern));
        }
    }

    /** Spring's 405, {@code OPTIONS} and {@code Allow} answers never count a route that is not released. */
    @Override
    protected HandlerMethod handleNoMatch(Set<RequestMappingInfo> infos, String lookupPath, HttpServletRequest request)
            throws ServletException {
        Set<RequestMappingInfo> visible = infos.stream()
                .filter(info -> {
                    UnreleasedCondition condition = unreleasedConditionOf(info);
                    return condition == null || condition.releasedFor(request, declaredMethods(info, request));
                })
                .collect(Collectors.toSet());
        return super.handleNoMatch(visible, lookupPath, request);
    }

    private static UnreleasedCondition unreleasedConditionOf(RequestMappingInfo info) {
        RequestCondition<?> condition = info.getCustomCondition();
        if (condition instanceof UnreleasedCondition unreleased) {
            return unreleased;
        }
        if (condition instanceof CompositeRequestCondition composite) {
            return composite.getConditions().stream()
                    .filter(UnreleasedCondition.class::isInstance).map(UnreleasedCondition.class::cast)
                    .findFirst().orElse(null);
        }
        return null;
    }

    /** The best of the matched patterns; null when the mapping has none. */
    private static String firstPattern(RequestMappingInfo matched) {
        PathPatternsRequestCondition patterns = matched.getPathPatternsCondition();
        return patterns == null || patterns.isEmptyPathMapping() ? null : patterns.getFirstPattern().getPatternString();
    }

    /** The matched mapping's method ({@code GET} for a {@code HEAD} it serves), else the request's. */
    private static String matchedMethod(RequestMappingInfo matched, HttpServletRequest request) {
        Set<RequestMethod> methods = matched.getMethodsCondition().getMethods();
        return methods.size() == 1 ? methods.iterator().next().name() : requestMethod(request);
    }

    private static List<String> declaredMethods(RequestMappingInfo info, HttpServletRequest request) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        return methods.isEmpty() ? List.of(requestMethod(request)) : methods.stream().map(Enum::name).toList();
    }

    /** The request's method; for a CORS preflight, the method it asks about. */
    private static String requestMethod(HttpServletRequest request) {
        String asked = request.getHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        return CorsUtils.isPreFlightRequest(request) && asked != null ? asked : request.getMethod();
    }

    /**
     * Matches an {@code @Unreleased} route only when its flag is on for the caller, decided by
     * {@link RouteGateRule}: an in-memory lookup, with the caller from the security context. A
     * route without a pattern never matches (fail-closed).
     */
    static final class UnreleasedCondition implements RequestCondition<UnreleasedCondition> {

        private final RequestMappingInfo route;
        private final Client flags;

        UnreleasedCondition(RequestMappingInfo route, Client flags) {
            this.route = route;
            this.flags = flags;
        }

        @Override
        public UnreleasedCondition combine(UnreleasedCondition other) {
            return this;
        }

        @Override
        public UnreleasedCondition getMatchingCondition(HttpServletRequest request) {
            RequestMappingInfo matched = route.getMatchingCondition(request);
            if (matched == null) {
                return null;
            }
            return releasedFor(request, List.of(matchedMethod(matched, request))) ? this : null;
        }

        @Override
        public int compareTo(UnreleasedCondition other, HttpServletRequest request) {
            return 0;
        }

        /** Whether the route's flag is on for the caller, for any of {@code methods}. */
        boolean releasedFor(HttpServletRequest request, List<String> methods) {
            PathPatternsRequestCondition patterns = route.getPathPatternsCondition();
            PathPatternsRequestCondition matched = patterns == null ? null : patterns.getMatchingCondition(request);
            if (matched == null || matched.isEmptyPathMapping()) {
                return false;
            }
            String pattern = matched.getFirstPattern().getPatternString();
            Caller caller = CallerArgumentResolver.currentOrNull();
            for (String method : methods) {
                String flag = RouteGateRule.routeFlag(method, pattern);
                if (RouteGateRule.decide(flags, flag, true, caller) == RouteDecision.ALLOW) {
                    return true;
                }
                log.debug("Unreleased route hidden: flag={}", flag);
            }
            return false;
        }

        @Override
        public String toString() {
            return "@Unreleased";
        }
    }
}
