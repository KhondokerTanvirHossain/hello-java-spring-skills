package com.elioo.appointment.core.flags;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;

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
 *       takes any method, is the {@code GET} route's flag. Each lookup clears the last one's
 *       record, and the record names its handler, so a FORWARD or ERROR dispatch is never decided
 *       on the original dispatch's match.</li>
 *   <li>An {@code @Unreleased} mapping that takes a released one's requests (equal to it but for
 *       its condition and its path variables' names) refuses startup ({@link #refuseShadowing}),
 *       as two equal mappings do without the gate. So does one whose route flag a released mapping
 *       names too, whatever their params, headers or media types: one flag cannot keep one route
 *       hidden and the other on.</li>
 * </ul>
 * Every controller this mapping serves is gated the same way, Spring's and libraries' own included
 * (Boot's error controller, springdoc's {@code /v3/api-docs}): they get a flag name like any route
 * and answer normally while no such flag exists. Actuator's endpoints have their own mapping and
 * are never gated. The gate names flags by path pattern, so this mapping refuses to start with Ant
 * path matching. The security chain has run before any of this: mapping happens in the
 * {@code DispatcherServlet}.
 *
 * <p>{@link #registeredRoutes()} lists the service's own routes for the flags server (P47).
 */
@Slf4j
public class FeatureGateMapping extends RequestMappingHandlerMapping {

    /** Request attribute: the matched route's flag, {@code route.<METHOD>.<pattern>}. */
    public static final String ROUTE_FLAG = FeatureGateMapping.class.getName() + ".routeFlag";

    /** Request attribute, {@code true} when the matched route is {@code @Unreleased}. */
    public static final String ROUTE_UNRELEASED = FeatureGateMapping.class.getName() + ".routeUnreleased";

    /** Request attribute: the matched route's Java method, which ties the match to its handler. */
    static final String ROUTE_METHOD = FeatureGateMapping.class.getName() + ".routeMethod";

    private static final List<String> MATCH_ATTRIBUTES = List.of(ROUTE_FLAG, ROUTE_UNRELEASED, ROUTE_METHOD);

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
        refuseShadowing(getHandlerMethods());
    }

    @Override
    public void registerMapping(RequestMappingInfo mapping, Object handler, Method method) {
        Map<RequestMappingInfo, HandlerMethod> withIt = new HashMap<>(getHandlerMethods());
        withIt.put(mapping, createHandlerMethod(handler, method));
        refuseShadowing(withIt);
        super.registerMapping(mapping, handler, method);
    }

    /**
     * The service's routes, for its registration with the flags server (P47, spec §5.4): each path
     * pattern of each mapping, once per declared method, as its route flag, sorted by flag.
     *
     * <ul>
     *   <li>Released when the mapping has no {@code @Unreleased}. No flag is both: startup refuses
     *       an {@code @Unreleased} mapping whose flag a released one names ({@link #refuseShadowing}).
     *       Mappings that differ only in params, headers or media types name one flag, listed once.</li>
     *   <li>Only the service's own controllers: a handler whose type is under
     *       {@code org.springframework.} or {@code org.springdoc.} (Boot's error controller,
     *       springdoc's {@code /v3/api-docs}) is left out.</li>
     *   <li>A mapping that declares no method is left out, with one DEBUG line: its flag's method is
     *       only known per request.</li>
     * </ul>
     */
    public List<FlagRegistration.Route> registeredRoutes() {
        Map<String, Boolean> released = new TreeMap<>();
        getHandlerMethods().forEach((info, handler) -> {
            if (isFrameworks(handler.getBeanType())) {
                return;
            }
            UnreleasedCondition condition = unreleasedConditionOf(info);
            RequestMappingInfo route = condition == null ? info : condition.route;
            Set<RequestMethod> methods = route.getMethodsCondition().getMethods();
            if (methods.isEmpty()) {
                log.debug("Route not registered, it declares no method: handler={}", handler);
                return;
            }
            route.getPatternValues().forEach(pattern -> methods.forEach(method -> released.merge(
                    RouteGateRule.routeFlag(method.name(), pattern), condition == null, Boolean::logicalAnd)));
        });
        return released.entrySet().stream()
                .map(flag -> new FlagRegistration.Route(flag.getKey(), flag.getValue()))
                .toList();
    }

    private static boolean isFrameworks(Class<?> handlerType) {
        String name = handlerType.getName();
        return name.startsWith("org.springframework.") || name.startsWith("org.springdoc.");
    }

    /**
     * Refuses an {@code @Unreleased} mapping that takes a released one's requests: the same method
     * (or any method) and a pattern of the same shape ({@link RouteGateRule#patternShape}: path
     * variables count without their names), with equal params, headers, consumes and produces.
     * Spring sees two different mappings, both matching with equal specificity, and prefers the one
     * with the condition, so the unreleased route would silently answer in the released one's place
     * while its flag is on; without the gate, the two are an ambiguous mapping.
     *
     * <p>It also refuses an {@code @Unreleased} mapping whose route flag a released mapping names,
     * whatever their params, headers, consumes and produces; a mapping that declares no method names
     * every method's flag. One flag is one switch for both routes: the released route registers it
     * on (or it is on already), and the unreleased route, more specific by its params, answers.
     */
    static void refuseShadowing(Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        Map<RouteShape, HandlerMethod> released = new HashMap<>();
        Map<RouteShape, HandlerMethod> unreleased = new HashMap<>();
        handlerMethods.forEach((info, handler) -> {
            UnreleasedCondition condition = unreleasedConditionOf(info);
            Map<RouteShape, HandlerMethod> side = condition == null ? released : unreleased;
            RouteShape.of(condition == null ? info : condition.route).forEach(shape -> side.put(shape, handler));
        });
        unreleased.forEach((shape, handler) -> {
            HandlerMethod shadowed = released.get(shape);
            if (shadowed != null) {
                throw new IllegalStateException("Ambiguous mapping: the @Unreleased " + handler + " and the released "
                        + shadowed + " both map " + shape + " (path variables compared without their names). The "
                        + "unreleased route would answer in the released one's place while its flag is on (P41). "
                        + "Give them different mappings.");
            }
        });
        refuseSharedFlags(handlerMethods);
    }

    private static void refuseSharedFlags(Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        Map<String, List<RouteFlag>> releasedByPattern = new HashMap<>();
        List<RouteFlag> unreleased = new ArrayList<>();
        handlerMethods.forEach((info, handler) -> {
            UnreleasedCondition condition = unreleasedConditionOf(info);
            if (condition != null) {
                unreleased.addAll(RouteFlag.of(condition.route, handler));
            } else {
                RouteFlag.of(info, handler).forEach(released -> releasedByPattern
                        .computeIfAbsent(released.pattern(), pattern -> new ArrayList<>()).add(released));
            }
        });
        for (RouteFlag hidden : unreleased) {
            for (RouteFlag on : releasedByPattern.getOrDefault(hidden.pattern(), List.of())) {
                String flag = hidden.sharedWith(on);
                if (flag != null) {
                    throw new IllegalStateException("Shared route flag: the @Unreleased " + hidden.handler()
                            + " and the released " + on.handler() + " share the route flag " + flag
                            + " (params, headers and media types do not count; a mapping that declares no method "
                            + "names every method's flag). The released route turns it on, so the unreleased "
                            + "route would answer (P41). Give the unreleased route its own path or method.");
                }
            }
        }
    }

    /** One method ({@code *} when the mapping declares none) and one pattern of a mapping, with its handler. */
    private record RouteFlag(String method, String pattern, HandlerMethod handler) {

        private static final String ANY = "*";

        static List<RouteFlag> of(RequestMappingInfo info, HandlerMethod handler) {
            Set<RequestMethod> declared = info.getMethodsCondition().getMethods();
            List<String> methods = declared.isEmpty() ? List.of(ANY) : declared.stream().map(Enum::name).toList();
            return info.getPatternValues().stream()
                    .flatMap(pattern -> methods.stream().map(method -> new RouteFlag(method, pattern, handler)))
                    .toList();
        }

        /** The route flag both name; null when they name none in common. */
        String sharedWith(RouteFlag other) {
            if (!pattern.equals(other.pattern)) {
                return null;
            }
            if (method.equals(other.method) || ANY.equals(other.method)) {
                return flagOf(method);
            }
            return ANY.equals(method) ? flagOf(other.method) : null;
        }

        private String flagOf(String flagMethod) {
            return RouteGateRule.routeFlag(ANY.equals(flagMethod) ? "<METHOD>" : flagMethod, pattern);
        }
    }

    /** One method and one pattern of a mapping, its variables unnamed, with the mapping's other conditions. */
    private record RouteShape(String method, String pattern, Object params, Object headers, Object consumes,
                              Object produces, Object custom) {

        static List<RouteShape> of(RequestMappingInfo info) {
            Set<RequestMethod> declared = info.getMethodsCondition().getMethods();
            List<String> methods = declared.isEmpty() ? List.of("*") : declared.stream().map(Enum::name).toList();
            return info.getPatternValues().stream()
                    .flatMap(pattern -> methods.stream().map(method -> new RouteShape(method,
                            RouteGateRule.patternShape(pattern), info.getParamsCondition(), info.getHeadersCondition(),
                            info.getConsumesCondition(), info.getProducesCondition(), customOf(info))))
                    .toList();
        }

        /** The mapping's own custom condition, out of any holders; null when it has none. */
        private static Object customOf(RequestMappingInfo info) {
            RequestCondition<?> condition = info.getCustomCondition();
            while (condition instanceof RequestConditionHolder holder) {
                condition = holder.getCondition();
            }
            return condition;
        }

        @Override
        public String toString() {
            return method + " " + pattern;
        }
    }

    /**
     * Each lookup starts without an earlier match: a FORWARD or ERROR dispatch reuses the request,
     * and must be decided on its own match, never on the original dispatch's. A match records its
     * handler's method too, so the gate trusts the record only for that handler.
     */
    @Override
    protected HandlerMethod lookupHandlerMethod(String lookupPath, HttpServletRequest request) throws Exception {
        MATCH_ATTRIBUTES.forEach(request::removeAttribute);
        HandlerMethod found = super.lookupHandlerMethod(lookupPath, request);
        if (found != null && request.getAttribute(ROUTE_FLAG) != null) {
            request.setAttribute(ROUTE_METHOD, found.getMethod());
        }
        return found;
    }

    /**
     * The flag this mapping recorded for {@code handler} in this dispatch; null when it did not
     * match that handler (another mapping did, or the record is an earlier dispatch's).
     */
    static String routeFlagFor(HttpServletRequest request, Object handler) {
        if (!(request.getAttribute(ROUTE_FLAG) instanceof String flag)) {
            return null;
        }
        if (handler instanceof HandlerMethod method && !method.getMethod().equals(request.getAttribute(ROUTE_METHOD))) {
            return null;
        }
        return flag;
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
