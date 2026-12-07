package com.elioo.appointment.core.flags;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.cors.reactive.CorsUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.reactive.result.condition.CompositeRequestCondition;
import org.springframework.web.reactive.result.condition.PatternsRequestCondition;
import org.springframework.web.reactive.result.condition.RequestCondition;
import org.springframework.web.reactive.result.condition.RequestConditionHolder;
import org.springframework.web.reactive.result.method.RequestMappingInfo;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;

import com.elioo.appointment.core.security.CallerContextFilter;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * The controllers' handler mapping, with the route gate's hooks (P41, spec §4). Supplied to WebFlux
 * through {@code WebFluxRegistrations} ({@link FeatureFlagsConfig}), which refuses to start when
 * any other {@code RequestMappingHandlerMapping} is installed ({@link #checkInstalled}).
 *
 * <ul>
 *   <li>An {@code @Unreleased} route carries an {@link UnreleasedCondition}: it matches only when
 *       its flag is on for the caller. Otherwise the route is not there for this request, for
 *       matching and for Spring's 405, {@code OPTIONS} and {@code Allow} answers alike, so the
 *       request gets exactly what a route that does not exist gets.</li>
 *   <li>Every match records its route's flag in {@link #ROUTE_FLAG} (and {@link #ROUTE_UNRELEASED}
 *       for an unreleased route), for {@link FeatureGate} to decide. The method is the matched
 *       mapping's; a {@code HEAD} served by a {@code GET} mapping, or by a mapping that takes any
 *       method, is the {@code GET} route's flag.</li>
 *   <li>An {@code @Unreleased} mapping that takes a released one's requests (equal to it but for
 *       its condition and its path variables' names) refuses startup ({@link #refuseShadowing}),
 *       as two equal mappings do without the gate. So does one whose route flag a released mapping
 *       names too, whatever their params, headers or media types: one flag cannot keep one route
 *       hidden and the other on.</li>
 * </ul>
 * Every controller this mapping serves is gated the same way, libraries' own included (springdoc's
 * {@code /v3/api-docs}): they get a flag name like any route and answer normally while no such flag
 * exists. Actuator's endpoints have their own mapping and are never gated. The condition decides
 * without subscribing: the caller is the one {@link CallerContextFilter} recorded on the exchange,
 * in the security chain, which has run before any mapping. The decision is an in-memory lookup:
 * nothing blocks the event loop.
 *
 * <p>{@link #registeredRoutes()} lists the service's own routes for the flags server (P47).
 */
@Slf4j
public class FeatureGateMapping extends RequestMappingHandlerMapping {

    /** Exchange attribute: the matched route's flag, {@code route.<METHOD>.<pattern>}. */
    public static final String ROUTE_FLAG = FeatureGateMapping.class.getName() + ".routeFlag";

    /** Exchange attribute, {@code true} when the matched route is {@code @Unreleased}. */
    public static final String ROUTE_UNRELEASED = FeatureGateMapping.class.getName() + ".routeUnreleased";

    /** Actuator's mapping for its own controller endpoints, under the management path only. */
    private static final String ACTUATOR_CONTROLLER_ENDPOINTS =
            "org.springframework.boot.webflux.actuate.endpoint.web.ControllerEndpointHandlerMapping";

    private final Client flags;

    public FeatureGateMapping(Client flags) {
        this.flags = flags;
    }

    /**
     * Refuses to start unless every {@code RequestMappingHandlerMapping} is this mapping: the routes
     * of another one (from {@code @EnableWebFlux}, or a second mapping bean) would skip the gate, so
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
                    + "FeatureGateMapping, which Spring Boot installs through WebFluxRegistrations; these are not: "
                    + others + ". Their routes would skip the gate. Remove @EnableWebFlux or the extra mapping bean.");
        }
    }

    @Override
    public void afterPropertiesSet() {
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
     *       {@code org.springframework.} or {@code org.springdoc.} (springdoc's
     *       {@code /v3/api-docs}) is left out.</li>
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
            route.getPatternsCondition().getPatterns().forEach(pattern -> methods.forEach(method -> released.merge(
                    RouteGateRule.routeFlag(method.name(), pattern.getPatternString()), condition == null,
                    Boolean::logicalAnd)));
        });
        return released.entrySet().stream()
                .map(flag -> new FlagRegistration.Route(flag.getKey(), flag.getValue()))
                .toList();
    }

    /**
     * Every controller route as {@code "<METHOD> <pattern>"} ({@code *} when the mapping declares
     * no method), whether it is {@code @Unreleased}, and its handler: for {@link FeatureGate}'s
     * check across controller and functional routes.
     */
    List<ControllerRoute> controllerRoutes() {
        List<ControllerRoute> routes = new ArrayList<>();
        getHandlerMethods().forEach((info, handler) -> {
            UnreleasedCondition condition = unreleasedConditionOf(info);
            RouteFlag.of(condition == null ? info : condition.route, handler).forEach(flag -> routes.add(
                    new ControllerRoute(flag.method() + " " + flag.pattern(), condition != null, handler)));
        });
        return routes;
    }

    /** A controller route: {@code "<METHOD> <pattern>"}, whether it is unreleased, and its handler. */
    record ControllerRoute(String key, boolean unreleased, HandlerMethod handler) {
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
            return info.getPatternsCondition().getPatterns().stream()
                    .map(PathPattern::getPatternString)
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
            return info.getPatternsCondition().getPatterns().stream()
                    .map(PathPattern::getPatternString)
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

    @Override
    protected RequestMappingInfo getMappingForMethod(Method method, Class<?> handlerType) {
        RequestMappingInfo info = super.getMappingForMethod(method, handlerType);
        if (info == null || !AnnotatedElementUtils.hasAnnotation(method, Unreleased.class)) {
            return info;
        }
        RequestCondition<?> existing = info.getCustomCondition();
        UnreleasedCondition unreleased = new UnreleasedCondition(info, flags);
        return info.mutate().customCondition(existing == null ? unreleased
                : new CompositeRequestCondition(existing, unreleased)).build();
    }

    @Override
    protected void handleMatch(RequestMappingInfo info, HandlerMethod handlerMethod, ServerWebExchange exchange) {
        super.handleMatch(info, handlerMethod, exchange);
        String pattern = firstPattern(info.getPatternsCondition());
        if (pattern != null) {
            exchange.getAttributes().put(ROUTE_FLAG, RouteGateRule.routeFlag(matchedMethod(info, exchange), pattern));
            exchange.getAttributes().put(ROUTE_UNRELEASED, unreleasedConditionOf(info) != null);
        }
    }

    /** Spring's 405, {@code OPTIONS} and {@code Allow} answers never count a route that is not released. */
    @Override
    protected HandlerMethod handleNoMatch(Set<RequestMappingInfo> infos, ServerWebExchange exchange) throws Exception {
        Set<RequestMappingInfo> visible = infos.stream()
                .filter(info -> {
                    UnreleasedCondition condition = unreleasedConditionOf(info);
                    return condition == null || condition.releasedFor(exchange, declaredMethods(info, exchange));
                })
                .collect(Collectors.toSet());
        return super.handleNoMatch(visible, exchange);
    }

    private static UnreleasedCondition unreleasedConditionOf(RequestMappingInfo info) {
        RequestCondition<?> condition = info.getCustomCondition();
        // A mutated RequestMappingInfo holds its custom condition in a holder inside a holder.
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
    private static String firstPattern(PatternsRequestCondition patterns) {
        return patterns == null || patterns.isEmptyPathMapping() ? null
                : patterns.getPatterns().iterator().next().getPatternString();
    }

    /** The matched mapping's method ({@code GET} for a {@code HEAD} it serves), else the request's. */
    private static String matchedMethod(RequestMappingInfo matched, ServerWebExchange exchange) {
        Set<RequestMethod> methods = matched.getMethodsCondition().getMethods();
        return methods.size() == 1 ? methods.iterator().next().name() : flagMethod(exchange);
    }

    private static List<String> declaredMethods(RequestMappingInfo info, ServerWebExchange exchange) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        return methods.isEmpty() ? List.of(flagMethod(exchange)) : methods.stream().map(Enum::name).toList();
    }

    /**
     * The flag's method for a mapping that names none: the request's ({@code GET} for a
     * {@code HEAD}); for a CORS preflight, the method it asks about.
     */
    private static String flagMethod(ServerWebExchange exchange) {
        String asked = exchange.getRequest().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        String method = CorsUtils.isPreFlightRequest(exchange.getRequest()) && asked != null
                ? asked : exchange.getRequest().getMethod().name();
        return RequestMethod.HEAD.name().equals(method) ? RequestMethod.GET.name() : method;
    }

    /**
     * Matches an {@code @Unreleased} route only when its flag is on for the caller, decided by
     * {@link RouteGateRule}. A route without a pattern never matches (fail-closed). Equal when its
     * route's mapping is, so Spring still refuses two identical mappings at startup.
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
        public UnreleasedCondition getMatchingCondition(ServerWebExchange exchange) {
            RequestMappingInfo matched = route.getMatchingCondition(exchange);
            if (matched == null) {
                return null;
            }
            return releasedFor(exchange, List.of(matchedMethod(matched, exchange))) ? this : null;
        }

        @Override
        public int compareTo(UnreleasedCondition other, ServerWebExchange exchange) {
            return 0;
        }

        /** Whether the route's flag is on for the caller, for any of {@code methods}. */
        boolean releasedFor(ServerWebExchange exchange, List<String> methods) {
            String pattern = firstPattern(route.getPatternsCondition().getMatchingCondition(exchange));
            if (pattern == null) {
                return false;
            }
            for (String method : methods) {
                String flag = RouteGateRule.routeFlag(method, pattern);
                if (RouteGateRule.decide(flags, flag, true, CallerContextFilter.callerOf(exchange))
                        == RouteDecision.ALLOW) {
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
