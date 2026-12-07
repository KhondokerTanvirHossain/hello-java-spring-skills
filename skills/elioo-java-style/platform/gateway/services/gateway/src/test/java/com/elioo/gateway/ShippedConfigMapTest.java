package com.elioo.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.bind.validation.ValidationBindHandler;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.yaml.snakeyaml.Yaml;

import com.elioo.gateway.edge.EdgeProperties;
import com.elioo.gateway.route.GatewayProperties;

/**
 * The shipped ConfigMap's {@code application-k8s.yml} (k8s/configmap.yaml, read from the project copy) bound
 * into the gateway's own properties, strictly: a key that does not bind (an unknown or misspelt one), a
 * missing required field or a route key that does not parse fails here and not at the first rollout. The
 * route table binds with {@code elioo.gateway.services}; every other key under {@code elioo.gateway} must
 * bind into the edge settings.
 */
class ShippedConfigMapTest {

    private static final Path CONFIGMAP = Path.of("../../k8s/configmap.yaml");
    private static final String SERVICES = "elioo.gateway.services.";

    @Test
    void applicationK8sYmlBindsStrictlyIntoTheGatewaysProperties() throws IOException {
        Map<String, Object> keys = keysOf(applicationK8sYml());

        GatewayProperties gateway = bindGateway(keys);
        assertThat(gateway.services()).containsKeys("appointment", "health-record");
        assertThat(gateway.services().values()).allSatisfy(service -> assertThat(service.uri()).isNotNull());
        var appointment = gateway.services().get("appointment");
        assertThat(appointment.versions()).containsKey("v1");
        assertThat(appointment.slowRoutes()).containsKey("GET /api/v2/appointment/admin/reports/**");
        assertThat(appointment.rateLimit()).hasSize(1);
        assertThat(appointment.bodyLimits()).hasSize(1);
        assertThat(appointment.responseTimeout()).isNotNull();

        assertThat(bindEdge(keys).trustedProxies()).isNotEmpty();
    }

    @Test
    void aMisspeltServiceKeyFailsTheBind() throws IOException {
        String mutated = applicationK8sYml().replace("        uri: http://appointment:8080",
                "        ur: http://appointment:8080");
        assertThat(mutated).isNotEqualTo(applicationK8sYml());

        assertThatThrownBy(() -> bindGateway(keysOf(mutated))).isInstanceOf(RuntimeException.class);
    }

    @Test
    void anUnknownEdgeKeyFailsTheBind() throws IOException {
        String mutated = applicationK8sYml().replace("trusted-proxies:", "trusted-proxy:");
        assertThat(mutated).isNotEqualTo(applicationK8sYml());

        assertThatThrownBy(() -> bindEdge(keysOf(mutated))).isInstanceOf(RuntimeException.class);
    }

    private static GatewayProperties bindGateway(Map<String, Object> keys) {
        Map<String, Object> services = new LinkedHashMap<>();
        keys.forEach((key, value) -> {
            if (key.startsWith(SERVICES)) {
                services.put(key, value);
            }
        });
        return strict(services).bind("elioo.gateway", Bindable.of(GatewayProperties.class), handler()).get();
    }

    private static EdgeProperties bindEdge(Map<String, Object> keys) {
        Map<String, Object> others = new LinkedHashMap<>();
        keys.forEach((key, value) -> {
            if (!key.startsWith(SERVICES)) {
                others.put(key, value);
            }
        });
        return strict(others).bind("elioo.gateway", Bindable.of(EdgeProperties.class), handler()).get();
    }

    /** Unknown keys fail, and so does anything Bean Validation refuses. */
    private static BindHandler handler() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return new NoUnboundElementsBindHandler(new ValidationBindHandler(validator));
    }

    private static Binder strict(Map<String, Object> keys) {
        return new Binder(ConfigurationPropertySources.from(new MapPropertySource("configmap", keys)));
    }

    private static Map<String, Object> keysOf(String yml) throws IOException {
        Map<String, Object> keys = new LinkedHashMap<>();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("application-k8s",
                new ByteArrayResource(yml.getBytes(StandardCharsets.UTF_8)))) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String name : enumerable.getPropertyNames()) {
                    keys.put(name, enumerable.getProperty(name));
                }
            }
        }
        return keys;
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
