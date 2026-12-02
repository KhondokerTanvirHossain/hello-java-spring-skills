package {{root}}.core.flags;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.servlet.mvc.condition.RequestConditionHolder;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import {{root}}.core.security.Caller;
import {{root}}.core.security.CallerArgumentResolver;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * The controllers' handler mapping, with the route gate's hooks (P41, spec §4). Supplied to Spring
 * MVC through {@code WebMvcRegistrations} ({@link FeatureFlagsConfig}), which refuses to start when
 * any other {@code RequestMappingHandlerMapping} is installed ({@link #checkInstalled}).
 *
 * <ul>
 *   <li>An {@code @Unreleased} route carries an {@link UnreleasedCondition}: it matches only when
 *       its flag is on for the caller. Otherwise the route is not there for this request, for
 *       matching and for Spring's 405, {@code OPTIONS} and {@code Allow} answers alike, so the
 *       request gets exactly what a route that does not exist gets.</li>
 *   <li>Every match records its route's flag in {@link #ROUTE_FLAG} (and {@link #ROUTE_UNRELEASED}
 *       for an unreleased route), for {@link FeatureGateInterceptor} to decide. The method is the
 *       matched mapping's; a {@code HEAD} served by a {@code GET} mapping, or by a mapping that
 *       takes any method, is the {@code GET} route's flag.</li>
 * </ul>
 * Every controller this mapping serves is gated the same way, Spring's and libraries' own included
 * (Boot's error controller, springdoc's {@code /v3/api-docs}): they get a flag name like any route
 * and answer normally while no such flag exists. Actuator's endpoints have their own mapping and
 * are never gated. The gate names flags by path pattern, so this mapping refuses to start with Ant
 * path matching. The security chain has run before any of this: mapping happens in the
 * {@code DispatcherServlet}.
 */
@Slf4j
public class FeatureGateMapping extends RequestMappingHandlerMapping {

    /** Request attribute: the matched route's flag, {@code route.<METHOD>.<pattern>}. */
    public static final String ROUTE_FLAG = FeatureGateMapping.class.getName() + ".routeFlag";

    /** Request attribute, {@code true} when the matched route is {@code @Unreleased}. */
    public static final String ROUTE_UNRELEASED = FeatureGateMapping.class.getName() + ".routeUnreleased";

    /** Actuator's mapping for its own controller endpoints, under the management path only. */
    private static final String ACTUATOR_CONTROLLER_ENDPOINTS =
            "org.springframework.boot.webmvc.actuate.endpoint.web.ControllerEndpointHandlerMapping";

    private final Client flags;

    public FeatureGateMapping(Client flags) {
        this.flags = flags;
    }

    /**
     * Refuses to start unless every {@code RequestMappingHandlerMapping} is this mapping: the routes
     * of another one (from {@code @EnableWebMvc}, or a second mapping bean) would skip the gate, so
     * unreleased routes would answer and switched-off ones stay on. Actuator's mapping for its
     * controller endpoints is the one exception: it serves only actuator's own endpoints, which are
     * never gated.
     */
    public static void checkInstalled(Map<String, ? extends RequestMappingHandlerMapping> mappings) {
        List<String> others = mappings.entrySet().stream()
                .filter(mapping -> !(mapping.getValue() instanceof FeatureGateMapping)
                        && !ACTUATOR_CONTROLLER_ENDPOINTS.equals(mapping.getValue().getClass().getName()))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
        if (!others.isEmpty()) {
            throw new IllegalStateException("The route gate (P41) needs every RequestMappingHandlerMapping to be its "
                    + "FeatureGateMapping, which Spring Boot installs through WebMvcRegistrations; these are not: "
                    + others + ". Their routes would skip the gate. Remove @EnableWebMvc or the extra mapping bean.");
        }
    }

    @Override
    public void afterPropertiesSet() {
        if (getPatternParser() == null) {
            throw new IllegalStateException("The route gate (P41) names a route's flag by its path pattern: set "
                    + "spring.mvc.pathmatch.matching-strategy=path-pattern-parser (the default), not ant-path-matcher");
        }
        super.afterPropertiesSet();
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
        String pattern = firstPattern(info.getPathPatternsCondition());
        if (pattern != null) {
            request.setAttribute(ROUTE_FLAG, RouteGateRule.routeFlag(matchedMethod(info, request), pattern));
            request.setAttribute(ROUTE_UNRELEASED, unreleasedConditionOf(info) != null);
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
        while (condition instanceof RequestConditionHolder holder) {
            condition = holder.getCondition();
        }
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

    /** The best of the patterns; null when there is none. */
    private static String firstPattern(PathPatternsRequestCondition patterns) {
        return patterns == null || patterns.isEmptyPathMapping() ? null : patterns.getFirstPattern().getPatternString();
    }

    /** The matched mapping's method ({@code GET} for a {@code HEAD} it serves), else the request's. */
    private static String matchedMethod(RequestMappingInfo matched, HttpServletRequest request) {
        Set<RequestMethod> methods = matched.getMethodsCondition().getMethods();
        return methods.size() == 1 ? methods.iterator().next().name() : flagMethod(request);
    }

    private static List<String> declaredMethods(RequestMappingInfo info, HttpServletRequest request) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        return methods.isEmpty() ? List.of(flagMethod(request)) : methods.stream().map(Enum::name).toList();
    }

    /**
     * The flag's method for a mapping that names none: the request's ({@code GET} for a
     * {@code HEAD}); for a CORS preflight, the method it asks about.
     */
    private static String flagMethod(HttpServletRequest request) {
        String asked = request.getHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        String method = CorsUtils.isPreFlightRequest(request) && asked != null ? asked : request.getMethod();
        return RequestMethod.HEAD.name().equals(method) ? RequestMethod.GET.name() : method;
    }

    /**
     * Matches an {@code @Unreleased} route only when its flag is on for the caller, decided by
     * {@link RouteGateRule}: an in-memory lookup, with the caller from the security context. A
     * route without a pattern never matches (fail-closed). Equal when its route's mapping is, so
     * Spring still refuses two identical mappings at startup.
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
            String pattern = firstPattern(patterns == null ? null : patterns.getMatchingCondition(request));
            if (pattern == null) {
                return false;
            }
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
        public boolean equals(Object other) {
            return other instanceof UnreleasedCondition that && route.equals(that.route);
        }

        @Override
        public int hashCode() {
            return route.hashCode();
        }

        @Override
        public String toString() {
            return "@Unreleased";
        }
    }
}
