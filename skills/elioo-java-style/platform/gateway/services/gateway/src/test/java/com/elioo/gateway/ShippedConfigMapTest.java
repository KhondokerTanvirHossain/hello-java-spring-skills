package com.elioo.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.context.properties.bind.validation.ValidationBindHandler;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.yaml.snakeyaml.Yaml;

import com.elioo.gateway.activity.ActivityProperties;
import com.elioo.gateway.auth.AuthProperties;
import com.elioo.gateway.auth.keycloak.KeycloakProperties;
import com.elioo.gateway.edge.EdgeProperties;
import com.elioo.gateway.limit.LimitProperties;
import com.elioo.gateway.resilience.BreakerProperties;
import com.elioo.gateway.route.GatewayProperties;
import com.elioo.gateway.tenant.RouteGroups;
import com.elioo.gateway.tenant.TenancyProperties;

/**
 * The shipped ConfigMap's {@code application-k8s.yml} (k8s/configmap.yaml, read from the project copy) bound
 * strictly into the gateway's own properties: an unknown or misspelt key, a missing required field or a route
 * key that does not parse fails here and not at the first rollout. Every key under {@code elioo.gateway} goes to
 * the record that owns its prefix, so a valid future key under rate-limits, activity, auth or breaker binds and
 * an unknown one fails.
 */
class ShippedConfigMapTest {

    private static final Path CONFIGMAP = Path.of("../../k8s/configmap.yaml");
    private static final String ROOT = "elioo.gateway.";

    @Test
    void applicationK8sYmlBindsStrictlyIntoTheGatewaysProperties() throws IOException {
        Bound bound = bindAll(keysOf(applicationK8sYml()));

        assertThat(bound.gateway().services()).containsKeys("appointment", "health-record");
        assertThat(bound.gateway().services().values()).allSatisfy(service -> assertThat(service.uri()).isNotNull());
        var appointment = bound.gateway().services().get("appointment");
        assertThat(appointment.versions()).containsKey("v1");
        assertThat(appointment.slowRoutes()).containsKey("GET /api/v2/appointment/admin/reports/**");
        assertThat(appointment.rateLimit()).hasSize(1);
        assertThat(appointment.bodyLimits()).hasSize(1);
        assertThat(appointment.responseTimeout()).isNotNull();
        assertThat(bound.edge().trustedProxies()).isNotEmpty();
    }

    @Test
    void tenancyExampleIsCommentedOut() throws IOException {
        String yml = applicationK8sYml();

        for (String example : new String[] {"enabled: true", "tenant-hosts: true", "mode: realm", "mode: organization",
                "mode: api-client", "app.example", "api.example"}) {
            assertThat(yml.lines().filter(line -> line.contains(example)).toList())
                    .as(example).isNotEmpty().allMatch(line -> line.stripLeading().startsWith("#"));
        }
        Map<String, Object> keys = keysOf(yml);
        assertThat(keys.keySet()).noneMatch(key -> key.contains("tenancy"));
        assertThat(bindAll(keys).gateway().services()).containsKeys("appointment", "health-record");
    }

    /**
     * The tenancy example, uncommented as its own comment says: the groups bind strictly, pass the gateway's checks,
     * and each group's paths reach the routes it is written for (/api/v<n>/<service>/<role>/...): a route in no group
     * would be 404. The rest still binds as before.
     */
    @Test
    void tenancyExampleUncommentedBindsAndReachesItsRoutes() throws IOException {
        Map<String, Object> keys = keysOf(withTenancyUncommented(applicationK8sYml()));
        assertThat(String.valueOf(keys.get("elioo.tenancy.enabled"))).isEqualTo("true");
        Map<String, Object> tenancy = new LinkedHashMap<>();
        Map<String, Object> rest = new LinkedHashMap<>();
        keys.forEach((key, value) -> {
            if (key.startsWith("elioo.gateway.tenancy.")) {
                tenancy.put(key, value);
            } else if (!key.startsWith("elioo.tenancy.")) {
                rest.put(key, value);
            }
        });

        TenancyProperties properties = new Binder(ConfigurationPropertySources.from(new MapPropertySource("tenancy", tenancy)))
                .bind("elioo.gateway.tenancy", Bindable.of(TenancyProperties.class), handler()).get();
        RouteGroups groups = new RouteGroups(properties.groups(), URI.create("https://app.example"));

        assertThat(properties.groups()).hasSize(3);
        assertThat(groups.match("acme.example", true, "/api/v2/appointment/patient/me").orElseThrow().name()).isEqualTo("app");
        assertThat(groups.match("app.example", false, "/api/v2/appointment/patient/me").orElseThrow().name())
                .isEqualTo("members");
        assertThat(groups.match("api.example", false, "/api/v2/appointment/partner/bookings").orElseThrow().name())
                .isEqualTo("partners");
        assertThat(groups.match("api.example", false, "/api/v1/health-record/partner/records/7").orElseThrow().name())
                .isEqualTo("partners");
        assertThat(bindAll(rest).gateway().services()).containsKeys("appointment", "health-record");
    }

    /** The YAML with each block marked {@code # tenancy:} uncommented, as the comment above them tells an operator to do. */
    private static String withTenancyUncommented(String yml) {
        List<String> out = new ArrayList<>();
        String block = null;
        for (String line : yml.lines().toList()) {
            String stripped = line.stripLeading();
            String indent = line.substring(0, line.length() - stripped.length());
            if (stripped.equals("# tenancy:")) {
                block = indent;
                out.add(indent + "tenancy:");
            } else if (block != null && line.startsWith(block + "#   ")) {
                out.add(block + line.substring(block.length() + 2));
            } else {
                block = null;
                out.add(line);
            }
        }
        String uncommented = String.join("\n", out);
        assertThat(uncommented).as("both tenancy blocks uncommented").doesNotContain("#   enabled: true")
                .doesNotContain("#   groups:");
        return uncommented;
    }

    @Test
    void validKeysUnderTheOtherPrefixesBind() throws IOException {
        Bound bound = bindAll(keysOf("""
                elioo:
                  gateway:
                    max-body-size: 2MB
                    cors:
                      allowed-origins: https://app.example
                    rate-limits:
                      ip: {replenish-rate: 10, burst-capacity: 20}
                    activity:
                      topic: gateway.activity.v1
                      queue-capacity: 500
                    breaker:
                      window: 30
                    auth:
                      provider: keycloak
                      introspection: {max-connections: 100}
                      keycloak:
                        client-id: demo-gateway
                        client-secret: s
                        public-issuer: https://auth.example/realms/demo
                        internal-url: http://keycloak:8080
                        public-base-url: https://app.example
                """));

        assertThat(bound.gateway().maxBodySize().toMegabytes()).isEqualTo(2);
        assertThat(bound.edge().cors().allowedOrigins()).containsExactly("https://app.example");
        assertThat(bound.limits().ip().replenishRate()).isEqualTo(10);
        assertThat(bound.activity().queueCapacity()).isEqualTo(500);
        assertThat(bound.breaker().window()).isEqualTo(30);
        assertThat(bound.auth().introspection().maxConnections()).isEqualTo(100);
        assertThat(bound.keycloak().clientId()).isEqualTo("demo-gateway");
    }

    @Test
    void aMisspeltServiceKeyFailsNamingIt() throws IOException {
        String mutated = applicationK8sYml().replace("        response-timeout: 10s", "        response-timout: 10s");
        assertThat(mutated).isNotEqualTo(applicationK8sYml());

        assertThatThrownBy(() -> bindAll(keysOf(mutated)))
                .hasRootCauseInstanceOf(UnboundConfigurationPropertiesException.class)
                .hasStackTraceContaining("response-timout");
    }

    @Test
    void aServiceWithoutAUriFailsValidationNamingIt() throws IOException {
        String mutated = applicationK8sYml().replace("      health-record:\n        uri: http://health-record:8080\n",
                "      health-record:\n        response-timeout: 5s\n");
        assertThat(mutated).isNotEqualTo(applicationK8sYml());

        assertThatThrownBy(() -> bindAll(keysOf(mutated)))
                .isInstanceOf(BindException.class)
                .hasRootCauseInstanceOf(BindValidationException.class)
                .hasStackTraceContaining("uri");
    }

    /**
     * A route's requests a minute times 60 (a request's cost, and the burst) must fit an int: a larger value stops
     * the gateway at startup, where before it bound and every request on the route was a 500.
     */
    @Test
    void aRouteRateLimitTooLargeForItsBucketFailsValidation() throws IOException {
        String largest = applicationK8sYml().replace("per-user-per-minute: 10", "per-user-per-minute: 35791394");
        String tooLarge = applicationK8sYml().replace("per-user-per-minute: 10", "per-user-per-minute: 35791395");
        assertThat(tooLarge).isNotEqualTo(applicationK8sYml());

        assertThat(bindAll(keysOf(largest)).gateway().services().get("appointment").rateLimit().values())
                .allSatisfy(limit -> assertThat(limit.perUserPerMinute()).isEqualTo(35_791_394));
        assertThatThrownBy(() -> bindAll(keysOf(tooLarge)))
                .isInstanceOf(BindException.class)
                .hasRootCauseInstanceOf(BindValidationException.class)
                .hasStackTraceContaining("perUserPerMinute");
    }

    /** Validated with no @Valid on the map: the binder validates every object it binds, at any depth (as Boot's does). */
    @Test
    void aRouteRateLimitBelowOneFailsValidation() throws IOException {
        String zero = applicationK8sYml().replace("per-user-per-minute: 10", "per-user-per-minute: 0");
        assertThat(zero).isNotEqualTo(applicationK8sYml());

        assertThatThrownBy(() -> bindAll(keysOf(zero)))
                .isInstanceOf(BindException.class)
                .hasRootCauseInstanceOf(BindValidationException.class)
                .hasStackTraceContaining("perUserPerMinute");
    }

    @Test
    void anUnknownEdgeKeyFailsNamingIt() throws IOException {
        String mutated = applicationK8sYml().replace("trusted-proxies:", "trusted-proxy:");
        assertThat(mutated).isNotEqualTo(applicationK8sYml());

        assertThatThrownBy(() -> bindAll(keysOf(mutated)))
                .hasRootCauseInstanceOf(UnboundConfigurationPropertiesException.class)
                .hasStackTraceContaining("trusted-proxy");
    }

    @Test
    void anUnknownKeyUnderAnotherPrefixFailsNamingIt() throws IOException {
        assertThatThrownBy(() -> bindAll(keysOf("elioo:\n  gateway:\n    rate-limits:\n      ip: {replenish-rat: 10}\n")))
                .hasRootCauseInstanceOf(UnboundConfigurationPropertiesException.class)
                .hasStackTraceContaining("replenish-rat");
        assertThatThrownBy(() -> bindAll(keysOf("elioo:\n  gateway:\n    breaker:\n      windw: 30\n")))
                .hasRootCauseInstanceOf(UnboundConfigurationPropertiesException.class)
                .hasStackTraceContaining("windw");
        assertThatThrownBy(() -> bindAll(keysOf("elioo:\n  gateway:\n    auth:\n      keycloak: {client-idd: x}\n")))
                .hasStackTraceContaining("client-idd");
        assertThatThrownBy(() -> bindAll(keysOf("elioo:\n  gateway:\n    nonsense: 1\n")))
                .hasStackTraceContaining("nonsense");
    }

    private record Bound(GatewayProperties gateway, EdgeProperties edge, LimitProperties limits,
            ActivityProperties activity, BreakerProperties breaker, AuthProperties auth, KeycloakProperties keycloak) {
    }

    /** Sends each key to the record that owns its prefix and binds each strictly; a key no record owns fails. */
    private static Bound bindAll(Map<String, Object> keys) {
        Map<String, Map<String, Object>> byOwner = new LinkedHashMap<>();
        keys.forEach((key, value) -> byOwner.computeIfAbsent(owner(key), o -> new LinkedHashMap<>()).put(key, value));
        return new Bound(
                bind(byOwner, "gateway", "elioo.gateway", GatewayProperties.class),
                bind(byOwner, "edge", "elioo.gateway", EdgeProperties.class),
                bind(byOwner, "limits", "elioo.gateway.rate-limits", LimitProperties.class),
                bind(byOwner, "activity", "elioo.gateway.activity", ActivityProperties.class),
                bind(byOwner, "breaker", "elioo.gateway.breaker", BreakerProperties.class),
                bind(byOwner, "auth", "elioo.gateway.auth", AuthProperties.class),
                bind(byOwner, "keycloak", "elioo.gateway.auth.keycloak", KeycloakProperties.class));
    }

    private static String owner(String key) {
        String name = key.startsWith(ROOT) ? key.substring(ROOT.length()) : "";
        if (name.startsWith("services.") || name.startsWith("connect-timeout") || name.startsWith("default-response-timeout")
                || name.startsWith("max-body-size")) {
            return "gateway";
        }
        if (name.startsWith("trusted-proxies") || name.startsWith("cors.")) {
            return "edge";
        }
        if (name.startsWith("rate-limits.")) {
            return "limits";
        }
        if (name.startsWith("activity.")) {
            return "activity";
        }
        if (name.startsWith("breaker.")) {
            return "breaker";
        }
        if (name.startsWith("auth.keycloak.")) {
            return "keycloak";
        }
        // Anything else under elioo.gateway is the edge settings' to refuse, naming the key.
        return name.startsWith("auth.") ? "auth" : "edge";
    }

    /** Binds one record from its own keys, strictly; a record with no keys is built from its defaults. */
    private static <T> T bind(Map<String, Map<String, Object>> byOwner, String owner, String prefix, Class<T> type) {
        Map<String, Object> own = byOwner.getOrDefault(owner, Map.of());
        Binder binder = new Binder(ConfigurationPropertySources.from(new MapPropertySource(owner, own)));
        return binder.bind(prefix, Bindable.of(type), handler()).orElse(null);
    }

    /** The order Boot itself uses: validation outermost, around the unbound-key check. */
    private static BindHandler handler() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return new ValidationBindHandler(new NoUnboundElementsBindHandler(BindHandler.DEFAULT), validator);
    }

    private static Map<String, Object> keysOf(String yml) {
        Map<String, Object> keys = new LinkedHashMap<>();
        for (PropertySource<?> source : loadYaml(yml)) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String name : enumerable.getPropertyNames()) {
                    keys.put(name, enumerable.getProperty(name));
                }
            }
        }
        return keys;
    }

    private static java.util.List<PropertySource<?>> loadYaml(String yml) {
        try {
            return new YamlPropertySourceLoader().load("application-k8s",
                    new ByteArrayResource(yml.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String applicationK8sYml() throws IOException {
        for (Object document : new Yaml().loadAll(Files.readString(CONFIGMAP, StandardCharsets.UTF_8))) {
            if (document instanceof Map<?, ?> map && map.get("data") instanceof Map<?, ?> data
                    && data.get("application-k8s.yml") instanceof String yml) {
                return yml;
            }
        }
        throw new IllegalStateException("k8s/configmap.yaml has no application-k8s.yml");
    }
}
