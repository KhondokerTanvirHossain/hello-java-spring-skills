package {{root}}.core.flags;

import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.cors.reactive.CorsUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RequestPredicate;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;
import org.springframework.web.reactive.resource.NoResourceFoundException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebHandler;
import org.springframework.web.util.pattern.PathPatternParser;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.security.CallerContextFilter;
import {{root}}.core.security.SecurityErrorWriter;
import {{root}}.core.validation.ErrorCode;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The route gate, reactive stack (P41, spec §4): decides a route by its flag
 * {@code route.<METHOD>.<pattern>} through {@link RouteGateRule}. It gates only the handlers of
 * {@link FeatureGateMapping} (annotated controllers) and of {@link RouterFunctionMapping}
 * (functional routes); actuator's, static resources' and every other mapping's handlers pass, as
 * do CORS preflights and a functional route without a path pattern.
 *
 * <p>A {@link HandlerMapping} placed first, in front of all the others: it asks them, in their own
 * order, for the request's handler (what the {@code DispatcherHandler} would do next), then
 * decides on what they found. So it runs after the security chain (a {@code WebFilter}, before any
 * mapping: a request without a token is already 401, exactly like one to a route that does not
 * exist) and after mapping (the matched pattern and handler are known).
 *
 * <ul>
 *   <li>Switched off (a released route, its flag off for the caller): answered here, 503
 *       {@code FEATURE_DISABLED} in the envelope, naming neither the flag nor the route, with one
 *       WARN line (decision, flag, pattern, trace id; never a request value) and nothing else
 *       logged.</li>
 *   <li>Unreleased, annotated: {@link FeatureGateMapping} never matches the route, so nothing
 *       reaches this gate.</li>
 *   <li>Unreleased, functional: the {@link NoResourceFoundException} a route that does not exist
 *       raises, so the same handler writes the same 404 {@code HTTP_404} and the same WARN; the
 *       gate's own line is DEBUG.</li>
 * </ul>
 *
 * <p>A functional route is unreleased when it carries the route attribute
 * {@code Unreleased.class.getName()} = {@code true}, set right after the route or after a nested
 * group ({@code .path(...)} or {@code .nest(...)}), which marks every route in it:
 * <pre>{@code
 * route().GET(RouteNames.RESOURCE, handler::list)
 *        .withAttribute(Unreleased.class.getName(), true)
 * }</pre>
 * Functional routes are read once, at startup, which refuses a marker it cannot place: one on
 * several routes at once (an {@code .add()} of a composed router) or on a route without a path.
 * The flag's method is the request's; a {@code HEAD} uses the {@code GET} flag unless a
 * {@code HEAD} route exists for the pattern. The caller is the one {@code CallerContextFilter}
 * recorded on the exchange. Every decision is an in-memory lookup: no I/O, no lock, nothing
 * blocking on the event loop.
 */
@Slf4j
public class FeatureGate implements HandlerMapping, Ordered, ApplicationContextAware, SmartInitializingSingleton {

    private static final String ANY_METHOD = "*";

    private final Client flags;
    private final SecurityErrorWriter errorWriter;
    private final WebHandler switchedOff;
    private ApplicationContext context;
    private volatile List<HandlerMapping> mappings = List.of();
    private volatile FunctionalRoutes functionalRoutes = FunctionalRoutes.NONE;

    public FeatureGate(Client flags, SecurityErrorWriter errorWriter) {
        this.flags = flags;
        this.errorWriter = errorWriter;
        this.switchedOff = exchange -> this.errorWriter.respond(exchange, ErrorCode.FEATURE_DISABLED);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void setApplicationContext(ApplicationContext context) {
        this.context = context;
    }

    /** Finds the other mappings, in their order, and reads the functional routes. */
    @Override
    public void afterSingletonsInstantiated() {
        List<HandlerMapping> found = new ArrayList<>(
                BeanFactoryUtils.beansOfTypeIncludingAncestors(context, HandlerMapping.class, true, false).values());
        found.remove(this);
        AnnotationAwareOrderComparator.sort(found);
        FunctionalRoutes routes = FunctionalRoutes.NONE;
        for (HandlerMapping mapping : found) {
            if (mapping instanceof RouterFunctionMapping functional && functional.getRouterFunction() != null) {
                routes = routes.and(FunctionalRoutes.scan(functional.getRouterFunction()));
            }
        }
        mappings = List.copyOf(found);
        functionalRoutes = routes;
    }

    /** The functional routes as read at startup; empty before. */
    FunctionalRoutes functionalRoutes() {
        return functionalRoutes;
    }

    @Override
    public Mono<Object> getHandler(ServerWebExchange exchange) {
        Mono<Match> match = Flux.fromIterable(mappings)
                .concatMap(mapping -> mapping.getHandler(exchange).map(handler -> new Match(mapping, handler)))
                .next();
        if (CorsUtils.isPreFlightRequest(exchange.getRequest())) {
            return match.map(Match::handler);
        }
        return match.flatMap(found -> gate(exchange, found));
    }

    private Mono<Object> gate(ServerWebExchange exchange, Match match) {
        Object handler = match.handler();
        if (handler instanceof HandlerMethod && exchange.getAttribute(FeatureGateMapping.ROUTE_FLAG) instanceof String flag) {
            return decide(exchange, handler, flag, false);
        }
        if (!(match.mapping() instanceof RouterFunctionMapping) || !(handler instanceof HandlerFunction<?>)) {
            return Mono.just(handler);
        }
        Object matched = exchange.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (matched == null) {
            return Mono.just(handler);
        }
        String pattern = matched.toString();
        String method = functionalRoutes.flagMethod(exchange.getRequest().getMethod().name(), pattern);
        return decide(exchange, handler, RouteGateRule.routeFlag(method, pattern),
                functionalRoutes.isUnreleased(method, pattern));
    }

    private Mono<Object> decide(ServerWebExchange exchange, Object handler, String flag, boolean unreleased) {
        RouteDecision decision = RouteGateRule.decide(flags, flag, unreleased, CallerContextFilter.callerOf(exchange));
        Object pattern = exchange.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE);
        String traceId = exchange.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID);
        return switch (decision) {
            case ALLOW -> Mono.just(handler);
            case UNRELEASED -> {
                log.debug("Unreleased route hidden: flag={}, pattern={}, traceId={}", flag, pattern, traceId);
                yield Mono.error(new NoResourceFoundException(exchange.getRequest().getURI(),
                        exchange.getRequest().getPath().value()));
            }
            case DISABLED -> {
                log.warn("Route refused: decision={}, flag={}, pattern={}, traceId={}", decision, flag, pattern, traceId);
                yield Mono.just(switchedOff);
            }
        };
    }

    private record Match(HandlerMapping mapping, Object handler) {
    }

    /**
     * The functional routes, read at startup: every route as {@code "<METHOD> <pattern>"} (method
     * {@code *} when the route takes any), and which of them are unreleased.
     */
    record FunctionalRoutes(Set<String> all, Set<String> unreleased) {

        static final FunctionalRoutes NONE = new FunctionalRoutes(Set.of(), Set.of());

        /**
         * Reads {@code routerFunction}'s routes.
         *
         * @throws IllegalStateException when an unreleased marker cannot be placed: on several
         *     routes at once, or on a route without a path
         */
        static FunctionalRoutes scan(RouterFunction<?> routerFunction) {
            RouteScan scan = new RouteScan();
            routerFunction.accept(scan);
            if (scan.markers > 0) {
                MarkerCheck.check(routerFunction);
            }
            return new FunctionalRoutes(Set.copyOf(scan.all), Set.copyOf(scan.unreleased));
        }

        FunctionalRoutes and(FunctionalRoutes other) {
            Set<String> allRoutes = new HashSet<>(all);
            allRoutes.addAll(other.all);
            Set<String> unreleasedRoutes = new HashSet<>(unreleased);
            unreleasedRoutes.addAll(other.unreleased);
            return new FunctionalRoutes(Set.copyOf(allRoutes), Set.copyOf(unreleasedRoutes));
        }

        boolean isUnreleased(String method, String pattern) {
            return unreleased.contains(key(method, pattern)) || unreleased.contains(key(ANY_METHOD, pattern));
        }

        /** The flag's method: the request's, except a {@code HEAD} with no {@code HEAD} route of its own, which is {@code GET}. */
        String flagMethod(String requestMethod, String pattern) {
            return HttpMethod.HEAD.name().equals(requestMethod) && !all.contains(key(requestMethod, pattern))
                    ? HttpMethod.GET.name() : requestMethod;
        }

        private static String key(String method, String pattern) {
            return method + " " + pattern;
        }
    }

    /**
     * Collects the routes and the unreleased ones. Spring's visitor announces a route's attributes
     * just before the route, or before the nested group they were set on.
     */
    private static final class RouteScan implements RouterFunctions.Visitor {

        private final Set<String> all = new HashSet<>();
        private final Set<String> unreleased = new HashSet<>();
        private final Deque<Scope> scopes = new ArrayDeque<>();
        private int markers;
        /** The attributes just visited carry the marker: it applies to the next route or nested group. */
        private boolean marked;

        RouteScan() {
            scopes.push(new Scope(List.of(""), false));
        }

        @Override
        public void startNested(RequestPredicate predicate) {
            Scope outer = scopes.element();
            scopes.push(new Scope(combine(outer.prefixes(), PredicateParts.of(predicate).paths),
                    outer.unreleased() || marked));
            marked = false;
        }

        @Override
        public void endNested(RequestPredicate predicate) {
            scopes.pop();
        }

        @Override
        public void route(RequestPredicate predicate, HandlerFunction<?> handlerFunction) {
            Scope scope = scopes.element();
            boolean isUnreleased = scope.unreleased() || marked;
            marked = false;
            PredicateParts parts = PredicateParts.of(predicate);
            for (String pattern : combine(scope.prefixes(), parts.paths)) {
                if (isUnreleased && pattern.isEmpty()) {
                    throw new IllegalStateException("The route attribute " + Unreleased.class.getName()
                            + " is on a route without a path: the gate names a route's flag by its path pattern");
                }
                Set<String> methods = new LinkedHashSet<>();
                parts.methods.forEach(method -> methods.add(method.name()));
                if (methods.isEmpty()) {
                    methods.add(ANY_METHOD);
                }
                for (String method : methods) {
                    all.add(FunctionalRoutes.key(method, pattern));
                    if (isUnreleased) {
                        unreleased.add(FunctionalRoutes.key(method, pattern));
                    }
                }
            }
        }

        @Override
        public void resources(Function<ServerRequest, Mono<Resource>> lookupFunction) {
            marked = false;
        }

        @Override
        public void attributes(Map<String, Object> attributes) {
            marked = isMarker(attributes);
            if (marked) {
                markers++;
            }
        }

        @Override
        public void unknown(RouterFunction<?> routerFunction) {
            marked = false;
        }

        /** Each prefix joined with each path the way Spring joins a nested pattern with its route's. */
        private static List<String> combine(List<String> prefixes, List<String> paths) {
            if (paths.isEmpty()) {
                return prefixes;
            }
            List<String> combined = new ArrayList<>();
            for (String prefix : prefixes) {
                for (String path : paths) {
                    combined.add(prefix.isEmpty() ? path
                            : PathPatternParser.defaultInstance.parse(prefix)
                                    .combine(PathPatternParser.defaultInstance.parse(path)).getPatternString());
                }
            }
            return combined;
        }

        private record Scope(List<String> prefixes, boolean unreleased) {
        }
    }

    private static boolean isMarker(Map<String, Object> attributes) {
        Object marker = attributes.get(Unreleased.class.getName());
        return Boolean.TRUE.equals(marker) || "true".equals(marker);
    }

    /**
     * Refuses a marker {@link RouteScan} would place on fewer routes than it covers. Spring's
     * visitor does not say where an attributed router ends, so a marker set on an {@code .add()} of
     * several routes would mark only the first and silently release the rest. Spring exposes no
     * public way to find the attributed routers, so they are found through the routers' fields;
     * when that is not possible, startup fails rather than guessing.
     */
    private static final class MarkerCheck {

        private static final String ATTRIBUTES_ROUTER = "AttributesRouterFunction";

        private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        static void check(RouterFunction<?> routerFunction) {
            try {
                new MarkerCheck().walk(routerFunction);
            } catch (MarkerRefused refused) {
                throw refused;
            } catch (RuntimeException e) {
                throw new IllegalStateException("The route attribute " + Unreleased.class.getName()
                        + " is used, but where it applies could not be verified (" + e.getClass().getSimpleName()
                        + "): an unverified marker could release an unreleased route", e);
            }
        }

        private void walk(Object node) {
            if (!(node instanceof RouterFunction<?> routerFunction) || !seen.add(node)) {
                return;
            }
            if (ATTRIBUTES_ROUTER.equals(node.getClass().getSimpleName())) {
                TopLevel topLevel = new TopLevel();
                routerFunction.accept(topLevel);
                if (topLevel.marked && topLevel.elements != 1) {
                    throw new MarkerRefused("The route attribute " + Unreleased.class.getName()
                            + " is on several routes at once (an .add() of a composed router): set it right after"
                            + " each route, or on a .path(...) or .nest(...) group");
                }
            }
            // Every field holding a router, inherited ones included.
            ReflectionUtils.doWithFields(node.getClass(), field -> {
                ReflectionUtils.makeAccessible(field);
                Object value = ReflectionUtils.getField(field, node);
                if (value instanceof Iterable<?> items) {
                    items.forEach(this::walk);
                } else {
                    walk(value);
                }
            }, field -> !Modifier.isStatic(field.getModifiers())
                    && (RouterFunction.class.isAssignableFrom(field.getType())
                            || Iterable.class.isAssignableFrom(field.getType())));
        }
    }

    /** A marker {@link MarkerCheck} refuses: it would leave routes released that it seems to cover. */
    private static final class MarkerRefused extends IllegalStateException {

        MarkerRefused(String message) {
            super(message);
        }
    }

    /** Whether an attributed router carries the marker, and how many routes or groups it holds at its top level. */
    private static final class TopLevel implements RouterFunctions.Visitor {

        private boolean first = true;
        private boolean marked;
        private int depth;
        private int elements;

        @Override
        public void attributes(Map<String, Object> attributes) {
            if (first) {
                marked = isMarker(attributes);
            }
            first = false;
        }

        @Override
        public void startNested(RequestPredicate predicate) {
            count(1);
            depth++;
        }

        @Override
        public void endNested(RequestPredicate predicate) {
            depth--;
        }

        @Override
        public void route(RequestPredicate predicate, HandlerFunction<?> handlerFunction) {
            count(1);
        }

        @Override
        public void resources(Function<ServerRequest, Mono<Resource>> lookupFunction) {
            count(1);
        }

        @Override
        public void unknown(RouterFunction<?> routerFunction) {
            // Its routes cannot be seen: never one route.
            count(2);
        }

        private void count(int routes) {
            first = false;
            if (depth == 0) {
                elements += routes;
            }
        }
    }

    /** The methods and paths a route's predicate names. */
    private static final class PredicateParts implements RequestPredicates.Visitor {

        private final Set<HttpMethod> methods = new LinkedHashSet<>();
        private final List<String> paths = new ArrayList<>();

        static PredicateParts of(RequestPredicate predicate) {
            PredicateParts parts = new PredicateParts();
            predicate.accept(parts);
            return parts;
        }

        @Override
        public void method(Set<HttpMethod> methods) {
            this.methods.addAll(methods);
        }

        @Override
        public void path(String pattern) {
            paths.add(pattern);
        }

        @Override
        @SuppressWarnings("removal")
        public void pathExtension(String extension) {
            // Not part of the route's pattern.
        }

        @Override
        public void header(String name, String value) {
            // Not part of the route's pattern.
        }

        @Override
        public void queryParam(String name, String value) {
            // Not part of the route's pattern.
        }

        @Override
        public void version(String version) {
            // Not part of the route's pattern.
        }

        @Override
        public void startAnd() {
            // Composition: the parts are collected wherever they appear.
        }

        @Override
        public void and() {
            // As startAnd.
        }

        @Override
        public void endAnd() {
            // As startAnd.
        }

        @Override
        public void startOr() {
            // As startAnd.
        }

        @Override
        public void or() {
            // As startAnd.
        }

        @Override
        public void endOr() {
            // As startAnd.
        }

        @Override
        public void startNegate() {
            // As startAnd.
        }

        @Override
        public void endNegate() {
            // As startAnd.
        }

        @Override
        public void unknown(RequestPredicate predicate) {
            // Nothing to read.
        }
    }
}
