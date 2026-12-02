package {{root}}.core.flags;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

import {{root}}.core.security.CallerContextFilter;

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
 *   <li>An {@code @Unreleased} mapping equal to a released one but for its condition refuses
 *       startup ({@link #refuseShadowing}), as two equal mappings do without the gate.</li>
 * </ul>
 * Every controller this mapping serves is gated the same way, libraries' own included (springdoc's
 * {@code /v3/api-docs}): they get a flag name like any route and answer normally while no such flag
 * exists. Actuator's endpoints have their own mapping and are never gated. The condition decides
 * without subscribing: the caller is the one {@link CallerContextFilter} recorded on the exchange,
 * in the security chain, which has run before any mapping. The decision is an in-memory lookup:
 * nothing blocks the event loop.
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
     * Refuses an {@code @Unreleased} mapping equal to a released one on everything but its
     * {@link UnreleasedCondition}. Spring sees two different mappings and prefers the one with the
     * condition, so the unreleased route would silently answer in the released one's place while
     * its flag is on; without the gate, the two are an ambiguous mapping.
     */
    static void refuseShadowing(Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        Map<RequestMappingInfo, HandlerMethod> released = new HashMap<>();
        Map<RequestMappingInfo, HandlerMethod> unreleased = new HashMap<>();
        handlerMethods.forEach((info, handler) -> {
            UnreleasedCondition condition = unreleasedConditionOf(info);
            if (condition == null) {
                released.put(info, handler);
            } else {
                unreleased.put(condition.route, handler);
            }
        });
        unreleased.forEach((route, handler) -> {
            HandlerMethod shadowed = released.get(route);
            if (shadowed != null) {
                throw new IllegalStateException("Ambiguous mapping: the @Unreleased " + handler + " and the released "
                        + shadowed + " both map " + route + ". The unreleased route would answer in the released one's "
                        + "place while its flag is on (P41). Give them different mappings.");
            }
        });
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
