package com.elioo.appointment.core.tenancy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import com.elioo.appointment.core.security.RouteTenancy;
import com.elioo.appointment.core.security.SecurityProperties;

import lombok.RequiredArgsConstructor;

/**
 * Tenant and platform routes at start-up (P51, R4): every {@code /api} route is exactly one of the
 * two, a {@code public} route is never a tenant route (it has no token, so no tenant), and a
 * platform pattern that matches no route is a typo.
 */
@RequiredArgsConstructor
public class TenantRoutes implements RouteTenancy {

    private final TenancyProperties properties;

    @Override
    public List<String> offending(Collection<String> patterns) {
        List<String> offending = new ArrayList<>();
        patterns.stream().filter(pattern -> pattern.startsWith("/api/")).distinct().forEach(pattern -> {
            boolean tenant = properties.isTenantRoute(pattern);
            boolean platform = properties.isPlatformRoute(pattern);
            if (tenant && platform) {
                offending.add(pattern + " (both)");
            } else if (!tenant && !platform) {
                offending.add(pattern + " (neither)");
            } else if (tenant && isPublic(pattern)) {
                offending.add(pattern + " (public tenant route)");
            }
        });
        properties.platformRoutes().stream()
                .filter(platform -> patterns.stream().noneMatch(route -> TenancyProperties.matches(platform, route)))
                .forEach(platform -> offending.add(platform + " (matches no route)"));
        return offending;
    }

    private static boolean isPublic(String pattern) {
        String[] segments = pattern.split("/");
        return segments.length >= 5 && SecurityProperties.PUBLIC_SEGMENT.equals(segments[4]);
    }
}
