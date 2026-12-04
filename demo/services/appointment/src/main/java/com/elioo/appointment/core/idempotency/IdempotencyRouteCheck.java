package com.elioo.appointment.core.idempotency;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.reactive.result.method.RequestMappingInfo;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

import com.elioo.appointment.core.security.SecurityProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * Refuses to start a service with a public route that takes an {@link IdempotencyKey} (GUIDE §6,
 * P44). A key is scoped to its caller's subject, and a public route has no caller: such a route
 * could only answer 401 at runtime. Reads the annotated controllers' mappings, as the route role
 * check does; only {@code /api/**} routes are checked. A functional route cannot declare the
 * parameter, so it is not read here: on a public route,
 * {@link IdempotencyKeyArgumentResolver#from} answers 401, since there is no caller.
 */
@Component
@Slf4j
public class IdempotencyRouteCheck implements ApplicationListener<ContextRefreshedEvent> {

    private int checkedRoutes;

    @Override
    public void onApplicationEvent(ContextRefreshedEvent event) {
        int routes = 0;
        for (RequestMappingHandlerMapping mapping
                : event.getApplicationContext().getBeansOfType(RequestMappingHandlerMapping.class).values()) {
            for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : mapping.getHandlerMethods().entrySet()) {
                if (takesTheKey(entry.getValue())) {
                    routes += verify(entry.getKey());
                }
            }
        }
        checkedRoutes = routes;
        log.info("Idempotent routes checked: {}", routes);
    }

    /** How many {@code /api} routes taking the key the last check read. */
    public int checkedRoutes() {
        return checkedRoutes;
    }

    private static boolean takesTheKey(HandlerMethod method) {
        return Arrays.stream(method.getMethodParameters())
                .anyMatch(parameter -> IdempotencyKey.class.equals(parameter.getParameterType()));
    }

    /** Throws for a public pattern; answers how many {@code /api} patterns the mapping has. */
    private static int verify(RequestMappingInfo info) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        List<String> patterns = info.getPatternsCondition().getPatterns().stream()
                .map(PathPattern::getPatternString)
                .filter(pattern -> pattern.startsWith("/api/"))
                .toList();
        for (String pattern : patterns) {
            String[] segments = pattern.split("/");
            if (segments.length > 4 && SecurityProperties.PUBLIC_SEGMENT.equals(segments[4])) {
                String method = methods.isEmpty() ? "ANY"
                        : methods.stream().map(RequestMethod::name).sorted().collect(Collectors.joining(","));
                throw new IllegalStateException("A public route takes IdempotencyKey: " + method + " " + pattern
                        + " (GUIDE §6: a public route cannot be idempotent)");
            }
        }
        return patterns.size();
    }
}
