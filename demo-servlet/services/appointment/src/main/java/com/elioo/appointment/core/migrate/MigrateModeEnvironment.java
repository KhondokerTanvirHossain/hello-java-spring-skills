package com.elioo.appointment.core.migrate;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Turns a migrate run into a run that only migrates (P51). When {@code elioo.migrate} is set it adds a
 * source of highest precedence, so nothing the service sets can undo it: no web server, no Liquibase at
 * start-up (the migrator runs it itself), no Kafka, no flags server, no audit. Beans are made lazily,
 * too: a migrate run needs the migrator and nothing else, and a bean that needs what the switches above
 * turned off (an audit adapter needs {@code AuditOutbox}) must not stop the run from starting. A tenant
 * export run ({@code elioo.export}, R21) is the same kind of run and gets the same seven properties.
 * Registered in {@code META-INF/spring.factories}; it runs after the configuration files are read, so a
 * value in {@code application.properties} counts as much as a command-line one.
 */
public final class MigrateModeEnvironment implements EnvironmentPostProcessor, Ordered {

    /** The name of the source this adds. */
    static final String SOURCE = "elioo-migrate-mode";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!isSet(environment, "elioo.migrate") && !isSet(environment, "elioo.export")) {
            return;
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("spring.main.web-application-type", "none");
        properties.put("spring.liquibase.enabled", "false");
        properties.put("elioo.messaging.enabled", "false");
        properties.put("spring.kafka.listener.auto-startup", "false");
        properties.put("elioo.flags.enabled", "false");
        properties.put("elioo.audit.enabled", "false");
        properties.put("spring.main.lazy-initialization", "true");
        environment.getPropertySources().addFirst(new MapPropertySource(SOURCE, properties));
    }

    private static boolean isSet(ConfigurableEnvironment environment, String key) {
        String value = environment.getProperty(key);
        return value != null && !value.isBlank();
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
