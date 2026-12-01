package com.elioo.appointment.core.filters;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code elioo.web.request-log.*} (GUIDE §7). A service changes the request filter through these
 * properties, not by replacing the filter (GUIDE §3).
 *
 * @param enabled   one INFO line per request and per response
 * @param skipPaths path prefixes never logged (health checks and API docs would drown the log)
 */
@ConfigurationProperties("elioo.web.request-log")
public record RequestLogProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue({"/actuator", "/swagger-ui", "/v3/api-docs", "/webjars"}) List<String> skipPaths) {
}
