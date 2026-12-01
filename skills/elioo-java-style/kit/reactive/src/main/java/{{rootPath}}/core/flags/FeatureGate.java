package {{root}}.core.flags;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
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
import org.springframework.web.util.pattern.PathPatternParser;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.security.CallerArgumentResolver;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The route gate, reactive stack (P41, spec §4): decides each route by its flag
 * {@code route.<METHOD>.<pattern>} through {@link RouteGateRule}, for annotated controllers and
 * functional routes alike.
 *
 * <p>A {@link HandlerMapping} placed first, in front of all the others: it asks them, in their own
 * order, for the request's handler (exactly what the {@code DispatcherHandler} would do next), then
 * decides on the handler they found. So it runs after the security chain (a {@code WebFilter},
 * before any mapping: a request without a token is already 401, exactly like one to a route that
 * does not exist) and after mapping (the matched pattern and handler are known). A refusal is an
 * error from mapping, which the {@code DispatcherHandler} hands to GlobalExceptionHandler on the
 * same path as its own "no handler" error. Only controller methods and functional handlers are
 * gated; static resources and Spring's own handlers pass.
 *
 * <ul>
 *   <li>Unreleased: the {@link NoResourceFoundException} a route that does not exist raises, so
 *       the same handler writes the same 404 {@code HTTP_404}.</li>
 *   <li>Switched off: {@code AppException(FEATURE_DISABLED)}, 503.</li>
 * </ul>
 * Each refusal logs one WARN line: the decision, flag, pattern and trace id, never a request value.
 *
 * <p>Unreleased is {@code @Unreleased} on a controller method, or on a functional route the route
 * attribute {@code Unreleased.class.getName()} = {@code true}, set right after the route or after a
 * nested group ({@code .path(...)} or {@code .nest(...)}), which marks every route in it:
 * <pre>{@code
 * route().GET(RouteNames.RESOURCE, handler::list)
 *        .withAttribute(Unreleased.class.getName(), true)
 * }</pre>
 * Functional routes are read once, at startup. The decision is an in-memory lookup: no I/O, no
 * lock, nothing blocking on the event loop.
 */
@Slf4j
public class FeatureGate implements HandlerMapping, Ordered, ApplicationContextAware, SmartInitializingSingleton {

    private static final String ANY_METHOD = "*";

    private final Client flags;
    private ApplicationContext context;
    private volatile List<HandlerMapping> mappings = List.of();
    private volatile Set<String> unreleasedFunctionalRoutes = Set.of();

    public FeatureGate(Client flags) {
        this.flags = flags;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void setApplicationContext(ApplicationContext context) {
        this.context = context;
    }

    /** Finds the other mappings, in their order, and the functional routes marked unreleased. */
    @Override
    public void afterSingletonsInstantiated() {
        List<HandlerMapping> found = new ArrayList<>(
                BeanFactoryUtils.beansOfTypeIncludingAncestors(context, HandlerMapping.class, true, false).values());
        found.remove(this);
        AnnotationAwareOrderComparator.sort(found);
        Set<String> unreleased = new HashSet<>();
        for (HandlerMapping mapping : found) {
            if (mapping instanceof RouterFunctionMapping functional && functional.getRouterFunction() != null) {
                functional.getRouterFunction().accept(new UnreleasedRoutes(unreleased));
            }
        }
        mappings = List.copyOf(found);
        unreleasedFunctionalRoutes = Set.copyOf(unreleased);
    }

    @Override
    public Mono<Object> getHandler(ServerWebExchange exchange) {
        Mono<Object> handler = Flux.fromIterable(mappings).concatMap(mapping -> mapping.getHandler(exchange)).next();
        if (CorsUtils.isPreFlightRequest(exchange.getRequest())) {
            return handler;
        }
        return handler.flatMap(found -> gate(exchange, found));
    }

    private Mono<Object> gate(ServerWebExchange exchange, Object handler) {
        boolean controller = handler instanceof HandlerMethod;
        if (!controller && !(handler instanceof HandlerFunction<?>)) {
            return Mono.just(handler);
        }
        Object matched = exchange.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE);
        String pattern = matched == null ? "" : matched.toString();
        String method = exchange.getRequest().getMethod().name();
        boolean unreleased = controller
                ? ((HandlerMethod) handler).hasMethodAnnotation(Unreleased.class)
                : unreleasedFunctionalRoutes.contains(key(method, pattern))
                        || unreleasedFunctionalRoutes.contains(key(ANY_METHOD, pattern));
        String flag = RouteGateRule.routeFlag(method, pattern);
        return CallerArgumentResolver.current()
                .map(caller -> RouteGateRule.decide(flags, flag, unreleased, caller))
                .switchIfEmpty(Mono.fromSupplier(() -> RouteGateRule.decide(flags, flag, unreleased, null)))
                .flatMap(decision -> decision == RouteDecision.ALLOW
                        ? Mono.just(handler)
                        : refuse(exchange, decision, flag, pattern));
    }

    private static Mono<Object> refuse(ServerWebExchange exchange, RouteDecision decision, String flag,
                                       String pattern) {
        log.warn("Route refused: decision={}, flag={}, pattern={}, traceId={}", decision, flag, pattern,
                exchange.getResponse().getHeaders().getFirst(HeaderNames.TRACE_ID));
        if (decision == RouteDecision.UNRELEASED) {
            return Mono.error(new NoResourceFoundException(exchange.getRequest().getURI(),
                    exchange.getRequest().getPath().value()));
        }
        return Mono.error(new AppException(ErrorCode.FEATURE_DISABLED, flag));
    }

    private static String key(String method, String pattern) {
        return method + " " + pattern;
    }

    /**
     * Collects the functional routes marked unreleased, as {@code "<METHOD> <pattern>"} keys (method
     * {@code *} when the route takes any). Spring's visitor announces a route's attributes just
     * before the route, or before the nested group they were set on.
     */
    private static final class UnreleasedRoutes implements RouterFunctions.Visitor {

        private final Set<String> keys;
        private final Deque<Scope> scopes = new ArrayDeque<>();
        /** The attributes just visited carry the marker: it applies to the next route or nested group. */
        private boolean marked;

        UnreleasedRoutes(Set<String> keys) {
            this.keys = keys;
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
            boolean unreleased = scope.unreleased() || marked;
            marked = false;
            if (!unreleased) {
                return;
            }
            PredicateParts parts = PredicateParts.of(predicate);
            for (String pattern : combine(scope.prefixes(), parts.paths)) {
                if (parts.methods.isEmpty()) {
                    keys.add(key(ANY_METHOD, pattern));
                }
                parts.methods.forEach(method -> keys.add(key(method.name(), pattern)));
            }
        }

        @Override
        public void resources(Function<ServerRequest, Mono<Resource>> lookupFunction) {
            marked = false;
        }

        @Override
        public void attributes(Map<String, Object> attributes) {
            Object marker = attributes.get(Unreleased.class.getName());
            marked = Boolean.TRUE.equals(marker) || "true".equals(marker);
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
