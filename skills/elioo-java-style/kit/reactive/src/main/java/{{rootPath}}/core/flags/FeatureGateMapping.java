package {{root}}.core.flags;

import java.lang.reflect.Method;
import java.util.List;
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
 * The controllers' handler mapping, with the route gate's two hooks (P41, spec §4). Supplied to
 * WebFlux through {@code WebFluxRegistrations} ({@link FeatureFlagsConfig}).
 *
 * <ul>
 *   <li>An {@code @Unreleased} route carries an {@link UnreleasedCondition}: it matches only when
 *       its flag is on for the caller. Otherwise the route is not there for this request, for
 *       matching and for Spring's 405, {@code OPTIONS} and {@code Allow} answers alike, so the
 *       request gets exactly what a route that does not exist gets.</li>
 *   <li>A released route: the match records its flag in {@link #ROUTE_FLAG}, for
 *       {@link FeatureGate} to decide. The method is the matched mapping's, so a {@code HEAD}
 *       served by a {@code GET} mapping is the {@code GET} route's flag.</li>
 * </ul>
 * The condition decides without subscribing: the caller is the one {@link CallerContextFilter}
 * recorded on the exchange, in the security chain, which has run before any mapping. The decision
 * is an in-memory lookup: nothing blocks the event loop.
 */
@Slf4j
public class FeatureGateMapping extends RequestMappingHandlerMapping {

    /** Exchange attribute: the matched released route's flag, {@code route.<METHOD>.<pattern>}. */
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
        return info.mutate().customCondition(existing == null ? unreleased
                : new CompositeRequestCondition(existing, unreleased)).build();
    }

    @Override
    protected void handleMatch(RequestMappingInfo info, HandlerMethod handlerMethod, ServerWebExchange exchange) {
        super.handleMatch(info, handlerMethod, exchange);
        if (unreleasedConditionOf(info) != null) {
            return;
        }
        String pattern = firstPattern(info.getPatternsCondition());
        if (pattern != null) {
            exchange.getAttributes().put(ROUTE_FLAG, RouteGateRule.routeFlag(matchedMethod(info, exchange), pattern));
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
        return methods.size() == 1 ? methods.iterator().next().name() : requestMethod(exchange);
    }

    private static List<String> declaredMethods(RequestMappingInfo info, ServerWebExchange exchange) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        return methods.isEmpty() ? List.of(requestMethod(exchange)) : methods.stream().map(Enum::name).toList();
    }

    /** The request's method; for a CORS preflight, the method it asks about. */
    private static String requestMethod(ServerWebExchange exchange) {
        String asked = exchange.getRequest().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        return CorsUtils.isPreFlightRequest(exchange.getRequest()) && asked != null
                ? asked : exchange.getRequest().getMethod().name();
    }

    /**
     * Matches an {@code @Unreleased} route only when its flag is on for the caller, decided by
     * {@link RouteGateRule}. A route without a pattern never matches (fail-closed).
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
        public String toString() {
            return "@Unreleased";
        }
    }
}
