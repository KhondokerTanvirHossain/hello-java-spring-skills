package com.elioo.appointment.core.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.support.RouterFunctionMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.elioo.appointment.core.migrate.NotMigrating;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Refuses to start a service with a route under a role segment that {@code elioo.security.roles}
 * does not list (GUIDE §6, accepted: P20). Without it such a route would be denied at runtime by
 * the deny-by-default chain, and only a caller would find out. Reads the annotated controllers'
 * mappings, class-level prefixes included. Only {@code /api/**} routes are checked; {@code public}
 * is always allowed.
 *
 * <p>The servlet stack has no functional router (GUIDE §6): a {@code RouterFunction} bean refuses the
 * start too, since its routes are the ones this check cannot read. Boot's own
 * {@link RouterFunctionMapping} holds no router function unless one is declared.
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
        List<RouterFunction<?>> routers = routerFunctionsOf(context.getBeansOfType(RouterFunctionMapping.class).values());
        if (!routers.isEmpty()) {
            throw new IllegalStateException("A functional router is registered: " + routers
                    + ". The servlet stack routes through annotated controllers only, the routes this check reads"
                    + " (GUIDE §6: no functional router on the servlet stack)");
        }
        List<String> patterns = new ArrayList<>();
        for (RequestMappingHandlerMapping mapping : context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
            patterns.addAll(patternsOf(mapping));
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

    /** Every path pattern a mapping answers: class-level prefix and method path joined, each path of a mapping. */
    public static List<String> patternsOf(RequestMappingHandlerMapping mapping) {
        return mapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream())
                .toList();
    }

    /** The router functions the mappings hold; Boot's mapping holds none unless a {@code RouterFunction} bean exists. */
    static List<RouterFunction<?>> routerFunctionsOf(Collection<RouterFunctionMapping> mappings) {
        List<RouterFunction<?>> routers = new ArrayList<>();
        mappings.stream().map(RouterFunctionMapping::getRouterFunction).filter(Objects::nonNull).forEach(routers::add);
        return routers;
    }
}
