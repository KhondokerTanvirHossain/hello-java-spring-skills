package com.elioo.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;
import org.yaml.snakeyaml.Yaml;

import com.elioo.gateway.activity.ActivityProperties;
import com.elioo.gateway.edge.EdgeProperties;
import com.elioo.gateway.limit.LimitProperties;
import com.elioo.gateway.route.GatewayProperties;

/**
 * The shipped ConfigMap's {@code application-k8s.yml} (k8s/configmap.yaml, read from the project copy) bound
 * into the gateway's own properties: a key that does not bind, or a route key that does not parse, fails here
 * and not at the first rollout.
 */
class ShippedConfigMapTest {

    private static final Path CONFIGMAP = Path.of("../../k8s/configmap.yaml");

    @Test
    void applicationK8sYmlBindsIntoTheGatewaysProperties() throws IOException {
        Binder binder = binderFor(applicationK8sYml());

        GatewayProperties gateway = binder.bind("elioo.gateway", Bindable.of(GatewayProperties.class)).get();
        assertThat(gateway.services()).containsKeys("appointment", "health-record");
        var appointment = gateway.services().get("appointment");
        assertThat(appointment.versions()).containsKey("v1");
        assertThat(appointment.slowRoutes()).containsKey("GET /api/v2/appointment/admin/reports/**");
        assertThat(appointment.rateLimit()).hasSize(1);
        assertThat(appointment.bodyLimits()).hasSize(1);
        assertThat(appointment.responseTimeout()).isNotNull();

        EdgeProperties edge = binder.bind("elioo.gateway", Bindable.of(EdgeProperties.class)).get();
        assertThat(edge.trustedProxies()).isNotEmpty();

        // Nothing here overrides the limits or the activity settings: they bind (or default) without error.
        assertThat(binder.bind("elioo.gateway.rate-limits", Bindable.of(LimitProperties.class)).orElse(null)).isNull();
        assertThat(binder.bind("elioo.gateway.activity", Bindable.of(ActivityProperties.class)).orElse(null)).isNull();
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

    private static Binder binderFor(String yml) throws IOException {
        var sources = new YamlPropertySourceLoader().load("application-k8s",
                new ByteArrayResource(yml.getBytes(StandardCharsets.UTF_8)));
        var environment = new StandardEnvironment();
        for (PropertySource<?> source : sources) {
            environment.getPropertySources().addFirst(source);
        }
        ConfigurationPropertySources.attach(environment);
        return Binder.get(environment);
    }
}
