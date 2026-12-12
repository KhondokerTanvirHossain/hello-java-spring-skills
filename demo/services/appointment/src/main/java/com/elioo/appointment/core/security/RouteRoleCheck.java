package com.elioo.appointment.core.security;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RequestPredicate;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

import com.elioo.appointment.core.migrate.NotMigrating;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Refuses to start a service with a route under a role segment that {@code elioo.security.roles}
 * does not list (GUIDE §6, accepted: P20). Without it such a route would be denied at runtime by
 * the deny-by-default chain, and only a caller would find out. Reads both styles: annotated
 * controllers and functional routes, nesting included. Only {@code /api/**} routes are checked;
 * {@code public} is always allowed.
 */
@Component
@NotMigrating
@RequiredArgsConstructor
@Slf4j
public class RouteRoleCheck implements ApplicationListener<ContextRefreshedEvent> {

    private final SecurityProperties properties;
    private final ObjectProvider<RouteTenancy> tenancy;
    private int checkedRoutes;

    @Override
    public void onApplicationEvent(ContextRefreshedEvent event) {
        ApplicationContext context = event.getApplicationContext();
        List<String> patterns = new ArrayList<>();
        for (RequestMappingHandlerMapping mapping : context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
            mapping.getHandlerMethods().keySet().forEach(info ->
                    info.getPatternsCondition().getPatterns().stream().map(PathPattern::getPatternString).forEach(patterns::add));
        }
        for (RouterFunctionMapping mapping : context.getBeansOfType(RouterFunctionMapping.class).values()) {
            if (mapping.getRouterFunction() != null) {
                patterns.addAll(patternsOf(mapping.getRouterFunction()));
            }
        }
        verify(patterns, properties.roles(), tenancy.getIfAvailable());
        checkedRoutes = (int) patterns.stream().filter(pattern -> pattern.startsWith("/api/")).count();
        log.info("Route roles checked: {} API routes, roles {}", checkedRoutes, properties.roles());
    }

    /** How many {@code /api} routes the last check read: a check that read none proved nothing. */
    public int checkedRoutes() {
        return checkedRoutes;
    }

    /** Throws when any route sits under a role segment that is neither configured nor {@code public}. */
    static void verify(Collection<String> patterns, Collection<String> roles) {
        verify(patterns, roles, null);
    }

    /**
     * As {@link #verify(Collection, Collection)}, and with tenancy (P51, R4) also when a route is neither a tenant
     * nor a platform route, is both, or is a public tenant route, or when a platform pattern matches no route:
     * one exception names them all.
     */
    static void verify(Collection<String> patterns, Collection<String> roles, RouteTenancy tenancy) {
        List<String> offending = offending(patterns, Set.copyOf(roles));
        List<String> tenancyOffending = tenancy == null ? List.of() : tenancy.offending(patterns);
        if (offending.isEmpty() && tenancyOffending.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder();
        if (!offending.isEmpty()) {
            message.append("Routes under a role segment that elioo.security.roles ").append(roles)
                    .append(" does not list (nor 'public'): ").append(offending)
                    .append(". Paths are /api/v<n>/<service>/<role>/<resource> (GUIDE §6, accepted: P20)");
        }
        if (!tenancyOffending.isEmpty()) {
            message.append(message.isEmpty() ? "" : ". ")
                    .append("Routes that are neither tenant nor platform routes, are both, or are public tenant routes,")
                    .append(" and platform routes that match no route: ").append(tenancyOffending)
                    .append(". Set elioo.tenancy.tenant-routes and elioo.tenancy.platform-routes (P51)");
        }
        throw new IllegalStateException(message.toString());
    }

    /** The {@code /api} patterns whose fourth segment is no configured role and not {@code public}, in order. */
    static List<String> offending(Collection<String> patterns, Set<String> roles) {
        return patterns.stream()
                .filter(pattern -> pattern.startsWith("/api/"))
                .filter(pattern -> {
                    String[] segments = pattern.split("/");
                    if (segments.length < 5) {
                        return true;
                    }
                    String role = segments[4];
                    return !SecurityProperties.PUBLIC_SEGMENT.equals(role) && !roles.contains(role);
                })
                .distinct()
                .toList();
    }

    /** Every path pattern a functional router answers, with nested prefixes joined. */
    public static List<String> patternsOf(RouterFunction<?> routerFunction) {
        PatternCollector collector = new PatternCollector();
        routerFunction.accept(collector);
        return collector.patterns;
    }

    /**
     * Walks a router: nested path predicates push their prefixes, each route adds every prefix + each
     * of its own paths. A predicate may name more than one path ({@code path(a).or(path(b))}); every
     * one is kept, so no branch escapes the check. Spring nests by matching the prefix and handing
     * the remainder, which always starts with {@code /}, to the inner routes: plain concatenation is
     * the pattern a request matches ({@code PathPattern.combine} would replace a wildcard instead).
     */
    private static final class PatternCollector implements RouterFunctions.Visitor, RequestPredicates.Visitor {

        private final List<String> patterns = new ArrayList<>();
        private final Deque<List<String>> prefixes = new ArrayDeque<>();
        private List<String> paths = new ArrayList<>();

        private List<String> prefixes() {
            return prefixes.isEmpty() ? List.of("") : prefixes.peek();
        }

        private List<String> pathsOf(RequestPredicate predicate) {
            paths = new ArrayList<>();
            predicate.accept(this);
            return paths;
        }

        /** Every prefix followed by every own path; the prefixes alone when the predicate names no path. */
        private List<String> under(List<String> own) {
            if (own.isEmpty()) {
                return prefixes();
            }
            List<String> combined = new ArrayList<>();
            prefixes().forEach(prefix -> own.forEach(path -> combined.add(prefix + path)));
            return combined;
        }

        @Override
        public void startNested(RequestPredicate predicate) {
            prefixes.push(under(pathsOf(predicate)));
        }

        @Override
        public void endNested(RequestPredicate predicate) {
            prefixes.pop();
        }

        @Override
        public void route(RequestPredicate predicate, HandlerFunction<?> handlerFunction) {
            patterns.addAll(under(pathsOf(predicate)));
        }

        @Override
        public void resources(Function<ServerRequest, Mono<Resource>> lookupFunction) {
        }

        @Override
        public void attributes(Map<String, Object> attributes) {
        }

        @Override
        public void unknown(RouterFunction<?> routerFunction) {
        }

        @Override
        public void method(Set<HttpMethod> methods) {
        }

        @Override
        public void path(String pattern) {
            paths.add(pattern);
        }

        @Override
        @SuppressWarnings("removal")
        public void pathExtension(String extension) {
        }

        @Override
        public void version(String version) {
        }

        @Override
        public void header(String name, String value) {
        }

        @Override
        public void queryParam(String name, String value) {
        }

        @Override
        public void startAnd() {
        }

        @Override
        public void and() {
        }

        @Override
        public void endAnd() {
        }

        @Override
        public void startOr() {
        }

        @Override
        public void or() {
        }

        @Override
        public void endOr() {
        }

        @Override
        public void startNegate() {
        }

        @Override
        public void endNegate() {
        }

        @Override
        public void unknown(RequestPredicate predicate) {
        }
    }
}
