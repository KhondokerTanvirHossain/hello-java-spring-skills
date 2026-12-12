package com.elioo.gateway.route;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/**
 * The routes (P49): one entry per service, with its own versions, slow routes and limits. A key that
 * does not parse, a version key that is not {@code v<n>} or a service name that is not lower-kebab
 * stops the gateway at startup.
 *
 * <p>{@code slowRoutes} is a map, route key to timeout: a timeout has to live beside its route.
 */
@ConfigurationProperties("elioo.gateway")
@Validated
public record GatewayProperties(Map<String, @Valid ServiceRoute> services,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("10s") Duration defaultResponseTimeout,
        @DefaultValue("1MB") DataSize maxBodySize) {

    private static final Pattern SERVICE_NAME = Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final Pattern VERSION_KEY = Pattern.compile("v[1-9][0-9]*");

    public GatewayProperties {
        services = services == null ? Map.of() : services;
        services.keySet().forEach(name -> {
            if (!SERVICE_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("A service name is lower-kebab-case: " + name);
            }
        });
    }

    public record ServiceRoute(@NotNull URI uri, Map<String, URI> versions, Map<String, Duration> slowRoutes,
            Duration responseTimeout, Map<String, RouteRateLimit> rateLimit, Map<String, DataSize> bodyLimits) {

        public ServiceRoute {
            versions = versions == null ? Map.of() : versions;
            slowRoutes = slowRoutes == null ? Map.of() : slowRoutes;
            rateLimit = rateLimit == null ? Map.of() : rateLimit;
            bodyLimits = bodyLimits == null ? Map.of() : bodyLimits;
            versions.keySet().forEach(key -> {
                if (!VERSION_KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException("A version key is v<n>, such as v1: " + key);
                }
            });
            slowRoutes.keySet().forEach(RouteKey::parse);
            rateLimit.keySet().forEach(RouteKey::parse);
            bodyLimits.keySet().forEach(RouteKey::parse);
        }
    }

    /**
     * Layer 4's requests a minute. A request costs 60 tokens and the burst is 60 times this, so it stays under
     * {@code Integer.MAX_VALUE / 60}: a value that does not stops the gateway at startup, never a 500 at request time.
     */
    public record RouteRateLimit(@Positive @Max(Integer.MAX_VALUE / 60) int perUserPerMinute) {
    }
}
