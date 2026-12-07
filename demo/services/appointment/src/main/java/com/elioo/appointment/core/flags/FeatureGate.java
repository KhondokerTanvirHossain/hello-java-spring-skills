package com.elioo.appointment.core.flags;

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
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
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
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebHandler;
import org.springframework.web.util.pattern.PathPatternParser;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.validation.ErrorCode;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The route gate, reactive stack (P41, spec §4): decides a route by its flag
 * {@code route.<METHOD>.<pattern>} through {@link RouteGateRule}. It gates the handlers of
 * {@link FeatureGateMapping} (every controller it serves, libraries' own included: they answer
 * normally while no flag names them) and of {@link RouterFunctionMapping} (functional routes).
 * Actuator's, static resources' and every other mapping's handlers pass, as does a functional
 * route without a path pattern.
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
 *       logged. A CORS preflight to it is answered as usual.</li>
 *   <li>Unreleased, annotated: {@link FeatureGateMapping} never matches the route while it is not
 *       on. One that gets here anyway (its flag changed since matching, or an {@code @Unreleased}
 *       method matched by another mapping) raises the {@link NoResourceFoundException} a route that
 *       does not exist raises.</li>
 *   <li>Unreleased, functional, not on (a CORS preflight included): the match is passed over and
 *       what matching left on the exchange (attributes, CORS headers and status) is undone, so the
 *       next mappings answer exactly as for a route that does not exist. When none does, the gate
 *       ends the request as the {@code DispatcherHandler} ends one no mapping answers (404, or 403
 *       for a preflight): it never returns empty then, or the {@code DispatcherHandler} would ask
 *       the functional mapping again and serve the route. The gate's own line is DEBUG.</li>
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
 * several routes at once (an {@code .add()} of a composed router) or on a route without a path. It
 * also refuses an unreleased route whose flag a released route names too, functional or controller,
 * whatever their other predicates (a route with a path and no method names every method's flag):
 * one flag cannot keep one route hidden and the other on.
 * The flag's method is the request's; a {@code HEAD} uses the {@code GET} flag unless a
 * {@code HEAD} route exists for the pattern. The caller is the one {@code CallerContextFilter}
 * recorded on the exchange. Every decision is an in-memory lookup: no I/O, no contended lock (the
 * OpenFeature SDK's read lock is contended only at its startup and shutdown), nothing
 * blocking on the event loop.
 *
 * <p>{@link #registeredRoutes()} lists the functional routes for the flags server (P47).
 */
@Slf4j
public class FeatureGate implements HandlerMapping, Ordered, ApplicationContextAware, SmartInitializingSingleton {

    private static final String ANY_METHOD = "*";

    /** Ends a preflight no mapping answers: the {@code DispatcherHandler} does not invoke it. */
    private static final WebHandler PREFLIGHT_REFUSED = exchange -> Mono.empty();

    /** What a functional match leaves on the exchange; removed when the route is passed over. */
    private static final List<String> FUNCTIONAL_MATCH_ATTRIBUTES = List.of(BEST_MATCHING_HANDLER_ATTRIBUTE,
            BEST_MATCHING_PATTERN_ATTRIBUTE, URI_TEMPLATE_VARIABLES_ATTRIBUTE, RouterFunctions.REQUEST_ATTRIBUTE,
            RouterFunctions.MATCHING_PATTERN_ATTRIBUTE, RouterFunctions.URI_TEMPLATE_VARIABLES_ATTRIBUTE);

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
        mappings = List.copyOf(found);
        FunctionalRoutes routes = FunctionalRoutes.of(found.stream()
                .filter(RouterFunctionMapping.class::isInstance).map(RouterFunctionMapping.class::cast));
        found.stream().filter(FeatureGateMapping.class::isInstance).map(FeatureGateMapping.class::cast)
                .forEach(mapping -> refuseSharedFlags(mapping.controllerRoutes(), routes));
        functionalRoutes = routes;
    }

    /**
     * Refuses an unreleased route of one kind (controller or functional) whose flag a released
     * route of the other kind names: the same method and pattern, or the same pattern where either
     * takes any method, whatever their other conditions. The released route turns the flag on, and
     * the unreleased one would answer. Each kind refuses its own pairs at startup already.
     */
    private static void refuseSharedFlags(List<FeatureGateMapping.ControllerRoute> controllerRoutes,
                                          FunctionalRoutes functional) {
        for (FeatureGateMapping.ControllerRoute controller : controllerRoutes) {
            for (String route : functional.all()) {
                boolean functionalUnreleased = functional.unreleased().contains(route);
                String flag = controller.unreleased() == functionalUnreleased ? null
                        : FunctionalRoutes.sharedFlag(controller.key(), route);
                if (flag == null) {
                    continue;
                }
                String pair = controller.unreleased()
                        ? "the @Unreleased " + controller.handler() + " and the released functional route " + route
                        : "the unreleased functional route " + route + " and the released " + controller.handler();
                throw new IllegalStateException("Shared route flag: " + pair + " share the route flag " + flag
                        + " (other conditions do not count; a route that declares no method names every method's"
                        + " flag). The released route turns it on, so the unreleased route would answer (P41)."
                        + " Give the unreleased route its own path or method.");
            }
        }
    }

    /**
     * The functional routes, for the service's registration with the flags server (P47, spec §5.4):
     * each route's flag, released unless it is marked unreleased, sorted by flag. Read once the
     * context is up; empty before. A route that takes any method, or has no path, is left out, with
     * one DEBUG line: its flag is only known per request, or it has none.
     */
    public List<FlagRegistration.Route> registeredRoutes() {
        return functionalRoutes.registered();
    }

    /**
     * The first handler the other mappings find, decided. Never empty once an unreleased functional
     * route was passed over: the {@code DispatcherHandler} would then ask those mappings itself,
     * and the functional one would serve the route ungated. It ends instead the way the
     * {@code DispatcherHandler} ends a request no mapping answers.
     */
    @Override
    public Mono<Object> getHandler(ServerWebExchange exchange) {
        return Mono.defer(() -> {
            boolean preflight = CorsUtils.isPreFlightRequest(exchange.getRequest());
            AtomicBoolean passedOver = new AtomicBoolean();
            return Flux.fromIterable(mappings)
                    .concatMap(mapping -> mapping instanceof RouterFunctionMapping
                            ? functional(mapping, exchange, preflight, passedOver)
                            : mapping.getHandler(exchange).flatMap(handler -> gateController(exchange, handler, preflight)))
                    .next()
                    .switchIfEmpty(Mono.defer(() -> passedOver.get() ? noMapping(exchange, preflight) : Mono.empty()));
        });
    }

    /**
     * Asks a functional mapping and decides on its match. Matching has side effects an unreleased
     * route must not leave: exchange attributes, and the CORS processing's response headers and
     * status; they are undone when the route is passed over.
     */
    private Mono<Object> functional(HandlerMapping mapping, ServerWebExchange exchange, boolean preflight,
                                    AtomicBoolean passedOver) {
        return Mono.defer(() -> {
            MatchSideEffects before = MatchSideEffects.of(exchange);
            return mapping.getHandler(exchange).flatMap(handler -> gateFunctional(exchange, handler, preflight)
                    .switchIfEmpty(Mono.fromRunnable(() -> {
                        before.restore(exchange);
                        passedOver.set(true);
                    })));
        });
    }

    /**
     * What the {@code DispatcherHandler} answers when no mapping finds a handler: a preflight is
     * 403 with nothing else; any other request is its {@code ResponseStatusException} 404, which
     * goes through the same exception handler.
     */
    private static Mono<Object> noMapping(ServerWebExchange exchange, boolean preflight) {
        if (preflight) {
            exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return Mono.just(PREFLIGHT_REFUSED);
        }
        return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /**
     * A controller route, by the flag {@link FeatureGateMapping} recorded. An {@code @Unreleased}
     * method that comes without it (matched by another mapping) answers as a missing route.
     */
    private Mono<Object> gateController(ServerWebExchange exchange, Object handler, boolean preflight) {
        if (preflight || !(handler instanceof HandlerMethod method)) {
            return Mono.just(handler);
        }
        if (!(exchange.getAttribute(FeatureGateMapping.ROUTE_FLAG) instanceof String flag)) {
            if (method.hasMethodAnnotation(Unreleased.class)) {
                log.debug("Unreleased route matched without the gate's mapping, hidden: handler={}", method);
                return Mono.error(missing(exchange));
            }
            return Mono.just(handler);
        }
        boolean unreleased = Boolean.TRUE.equals(exchange.getAttribute(FeatureGateMapping.ROUTE_UNRELEASED));
        return switch (decide(exchange, flag, unreleased)) {
            case ALLOW -> Mono.just(handler);
            case UNRELEASED -> Mono.error(missing(exchange));
            case DISABLED -> Mono.just(switchedOff);
        };
    }

    /**
     * A functional route, by its method and matched pattern. An unreleased one that is not on is
     * passed over (empty), so the next mappings answer as for a route that does not exist; for a
     * CORS preflight, and for a request the CORS policy refused, too.
     */
    private Mono<Object> gateFunctional(ServerWebExchange exchange, Object handler, boolean preflight) {
        Object matched = exchange.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (matched == null) {
            return Mono.just(handler);
        }
        String pattern = matched.toString();
        String requestMethod = exchange.getRequest().getMethod().name();
        String asked = exchange.getRequest().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        if (preflight && asked != null) {
            requestMethod = asked;
        }
        FunctionalRoutes routes = functionalRoutes;
        String method = routes.flagMethod(requestMethod, pattern);
        boolean unreleased = routes.isUnreleased(method, pattern);
        if (!unreleased && (preflight || !(handler instanceof HandlerFunction<?>))) {
            return Mono.just(handler);
        }
        return switch (decide(exchange, RouteGateRule.routeFlag(method, pattern), unreleased)) {
            case ALLOW -> Mono.just(handler);
            case UNRELEASED -> Mono.empty();
            case DISABLED -> Mono.just(switchedOff);
        };
    }

    /** The decision, logged: a refusal of a released route at WARN, an unreleased route at DEBUG. */
    private RouteDecision decide(ServerWebExchange exchange, String flag, boolean unreleased) {
        RouteDecision decision = RouteGateRule.decide(flags, flag, unreleased, CallerContextFilter.callerOf(exchange));
        Object pattern = exchange.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE);
        String traceId = exchange.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID);
        if (decision == RouteDecision.UNRELEASED) {
            log.debug("Unreleased route hidden: flag={}, pattern={}, traceId={}", flag, pattern, traceId);
        } else if (decision == RouteDecision.DISABLED) {
            log.warn("Route refused: decision={}, flag={}, pattern={}, traceId={}", decision, flag, pattern, traceId);
        }
        return decision;
    }

    /**
     * What a functional match leaves behind, taken before matching: the response's status and
     * headers (CORS processing sets them) and the observation's path pattern. Restoring them, and
     * removing the match's exchange attributes, leaves the exchange as no match would.
     */
    private record MatchSideEffects(HttpStatusCode status, HttpHeaders headers, String observedPattern) {

        static MatchSideEffects of(ServerWebExchange exchange) {
            ServerHttpResponse response = exchange.getResponse();
            HttpHeaders headers = new HttpHeaders();
            response.getHeaders().forEach((name, values) -> headers.put(name, List.copyOf(values)));
            return new MatchSideEffects(response.getStatusCode(), headers,
                    ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                            .map(ServerRequestObservationContext::getPathPattern).orElse(null));
        }

        void restore(ServerWebExchange exchange) {
            FUNCTIONAL_MATCH_ATTRIBUTES.forEach(exchange.getAttributes()::remove);
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(status);
            response.getHeaders().clear();
            response.getHeaders().putAll(headers);
            ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                    .ifPresent(context -> context.setPathPattern(observedPattern));
        }
    }

    /** What a route that does not exist raises. */
    private static NoResourceFoundException missing(ServerWebExchange exchange) {
        return new NoResourceFoundException(exchange.getRequest().getURI(), exchange.getRequest().getPath().value());
    }

    /**
     * The functional routes, read from the router functions: every route as
     * {@code "<METHOD> <pattern>"} (method {@code *} when the route takes any), which of them are
     * unreleased, and the unreleased ones by shape, for documented paths written another way.
     */
    record FunctionalRoutes(Set<String> all, Set<String> unreleased, Set<String> unreleasedShapes) {

        static final FunctionalRoutes NONE = new FunctionalRoutes(Set.of(), Set.of(), Set.of());

        /** Reads the routes of every router function mapping. */
        static FunctionalRoutes of(Stream<RouterFunctionMapping> mappings) {
            return mappings.map(RouterFunctionMapping::getRouterFunction)
                    .filter(Objects::nonNull)
                    .map(FunctionalRoutes::scan)
                    .reduce(NONE, FunctionalRoutes::and);
        }

        /**
         * Reads {@code routerFunction}'s routes.
         *
         * @throws IllegalStateException when an unreleased marker cannot be placed: on several
         *     routes at once, or on a route without a path; or when an unreleased route's flag is a
         *     released route's too
         */
        static FunctionalRoutes scan(RouterFunction<?> routerFunction) {
            RouteScan scan = new RouteScan();
            routerFunction.accept(scan);
            if (scan.markers > 0) {
                MarkerCheck.check(routerFunction);
            }
            refuseSharedFlags(scan.released, scan.unreleased);
            Set<String> shapes = scan.unreleased.stream().map(FunctionalRoutes::shapeOfKey).collect(Collectors.toSet());
            return new FunctionalRoutes(Set.copyOf(scan.all), Set.copyOf(scan.unreleased), Set.copyOf(shapes));
        }

        /**
         * Refuses an unreleased route whose flag a released one names: the same method and pattern,
         * or the same pattern where either takes any method. Their other predicates (query params,
         * headers) do not count: the released route turns the flag on, and the unreleased one, more
         * specific or simply first, would answer.
         */
        private static void refuseSharedFlags(Set<String> released, Set<String> unreleased) {
            for (String hidden : unreleased) {
                for (String on : released) {
                    String flag = sharedFlag(hidden, on);
                    if (flag != null) {
                        throw new IllegalStateException("Shared route flag: the unreleased functional route " + hidden
                                + " and the released functional route " + on + " share the route flag " + flag
                                + " (query params and headers do not count; a route with no method names every"
                                + " method's flag). The released route turns it on, so the unreleased route would"
                                + " answer (P41). Give the unreleased route its own path or method.");
                    }
                }
            }
        }

        /** The route flag two routes ({@code "<METHOD> <pattern>"}) both name; null when they name none in common. */
        static String sharedFlag(String first, String second) {
            int firstSpace = first.indexOf(' ');
            int secondSpace = second.indexOf(' ');
            String pattern = first.substring(firstSpace + 1);
            if (!pattern.equals(second.substring(secondSpace + 1))) {
                return null;
            }
            String firstMethod = first.substring(0, firstSpace);
            String secondMethod = second.substring(0, secondSpace);
            if (!firstMethod.equals(secondMethod) && !ANY_METHOD.equals(firstMethod)
                    && !ANY_METHOD.equals(secondMethod)) {
                return null;
            }
            String method = ANY_METHOD.equals(firstMethod) ? secondMethod : firstMethod;
            return RouteGateRule.routeFlag(ANY_METHOD.equals(method) ? "<METHOD>" : method, pattern);
        }

        FunctionalRoutes and(FunctionalRoutes other) {
            return new FunctionalRoutes(union(all, other.all), union(unreleased, other.unreleased),
                    union(unreleasedShapes, other.unreleasedShapes));
        }

        /** Every route with a method and a path, as its flag; unreleased as {@link #isUnreleased} decides. */
        List<FlagRegistration.Route> registered() {
            Map<String, Boolean> released = new TreeMap<>();
            for (String route : all) {
                int space = route.indexOf(' ');
                String method = route.substring(0, space);
                String pattern = route.substring(space + 1);
                if (ANY_METHOD.equals(method) || pattern.isEmpty()) {
                    log.debug("Functional route not registered, it declares no method or no path: route={}", route);
                    continue;
                }
                released.merge(RouteGateRule.routeFlag(method, pattern), !isUnreleased(method, pattern),
                        Boolean::logicalAnd);
            }
            return released.entrySet().stream()
                    .map(flag -> new FlagRegistration.Route(flag.getKey(), flag.getValue()))
                    .toList();
        }

        boolean isUnreleased(String method, String pattern) {
            return unreleased.contains(key(method, pattern)) || unreleased.contains(key(ANY_METHOD, pattern));
        }

        /**
         * Whether a documented operation is an unreleased route's, compared by shape: variable
         * names and regexes, and a trailing slash, do not count, so a path written another way
         * than the route's pattern is still found (an over-match only hides more).
         */
        boolean isUnreleasedDocPath(String method, String path) {
            String shape = shape(path);
            return unreleasedShapes.contains(key(method, shape)) || unreleasedShapes.contains(key(ANY_METHOD, shape));
        }

        /** The flag's method: the request's, except a {@code HEAD} with no {@code HEAD} route of its own, which is {@code GET}. */
        String flagMethod(String requestMethod, String pattern) {
            return HttpMethod.HEAD.name().equals(requestMethod) && !all.contains(key(requestMethod, pattern))
                    ? HttpMethod.GET.name() : requestMethod;
        }

        private static String key(String method, String pattern) {
            return method + " " + pattern;
        }

        private static String shapeOfKey(String key) {
            int space = key.indexOf(' ');
            return key(key.substring(0, space), shape(key.substring(space + 1)));
        }

        /** The pattern with every {@code {variable}} written {@code {}} and no trailing slash. */
        static String shape(String pattern) {
            String shaped = RouteGateRule.patternShape(pattern);
            int last = shaped.length() - 1;
            return last > 0 && shaped.charAt(last) == '/' ? shaped.substring(0, last) : shaped;
        }

        private static Set<String> union(Set<String> first, Set<String> second) {
            Set<String> both = new HashSet<>(first);
            both.addAll(second);
            return Set.copyOf(both);
        }
    }

    /**
     * Collects the routes and the unreleased ones. Spring's visitor announces a route's attributes
     * just before the route, or before the nested group they were set on.
     */
    private static final class RouteScan implements RouterFunctions.Visitor {

        private final Set<String> all = new HashSet<>();
        private final Set<String> released = new HashSet<>();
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
                    String key = FunctionalRoutes.key(method, pattern);
                    all.add(key);
                    if (isUnreleased) {
                        unreleased.add(key);
                    } else {
                        released.add(key);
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
