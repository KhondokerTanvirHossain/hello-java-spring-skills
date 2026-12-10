package com.elioo.appointment.core.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * The properties a migrate run sets before anything reads them (P51): no web server, no start-up
 * Liquibase, no Kafka, no flags, no audit. A run without {@code elioo.migrate} is untouched.
 */
@DisplayName("MigrateModeEnvironment")
class MigrateModeEnvironmentTest {

    private static final String[] KEYS = {
        "spring.main.web-application-type", "spring.liquibase.enabled", "elioo.messaging.enabled",
        "spring.kafka.listener.auto-startup", "elioo.flags.enabled", "elioo.audit.enabled",
        "spring.main.lazy-initialization"
    };

    private static StandardEnvironment process(Map<String, Object> own) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("service", own));
        new MigrateModeEnvironment().postProcessEnvironment(environment, new SpringApplication());
        return environment;
    }

    @Test
    @DisplayName("deploy sets the six properties, and lazy initialization")
    void setsTheSixPropertiesOnlyWhenMigrating() {
        StandardEnvironment migrating = process(Map.of("elioo.migrate", "deploy"));

        assertThat(migrating.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(migrating.getProperty("spring.liquibase.enabled")).isEqualTo("false");
        assertThat(migrating.getProperty("elioo.messaging.enabled")).isEqualTo("false");
        assertThat(migrating.getProperty("spring.kafka.listener.auto-startup")).isEqualTo("false");
        assertThat(migrating.getProperty("elioo.flags.enabled")).isEqualTo("false");
        assertThat(migrating.getProperty("elioo.audit.enabled")).isEqualTo("false");
        // Lazy: an audit adapter that needs the AuditOutbox this switched off must not stop the run from starting.
        assertThat(migrating.getProperty("spring.main.lazy-initialization")).isEqualTo("true");
        assertThat(migrating.getPropertySources().get("elioo-migrate-mode")).isNotNull();
        assertThat(migrating.getPropertySources().iterator().next().getName()).isEqualTo("elioo-migrate-mode");

        StandardEnvironment normal = process(Map.of("elioo.messaging.enabled", "true"));
        for (String key : KEYS) {
            assertThat(normal.getProperty(key)).as(key).isEqualTo("elioo.messaging.enabled".equals(key) ? "true" : null);
        }
        assertThat(normal.getPropertySources().get("elioo-migrate-mode")).isNull();

        StandardEnvironment blank = process(Map.of("elioo.migrate", " "));
        assertThat(blank.getPropertySources().get("elioo-migrate-mode")).isNull();
    }

    @Test
    @DisplayName("an export run (elioo.export) sets the same seven properties as a migrate run")
    void exportSetsTheSameProperties() {
        StandardEnvironment migrating = process(Map.of("elioo.migrate", "deploy"));
        StandardEnvironment exporting = process(Map.of("elioo.export", "alpha", "elioo.messaging.enabled", "true",
                "spring.main.web-application-type", "servlet"));

        for (String key : KEYS) {
            assertThat(exporting.getProperty(key)).as(key).isEqualTo(migrating.getProperty(key));
        }
        assertThat(exporting.getPropertySources().iterator().next().getName()).isEqualTo("elioo-migrate-mode");
        assertThat(process(Map.of("elioo.export", "")).getPropertySources().get("elioo-migrate-mode")).isNull();
    }

    @Test
    @DisplayName("the service's own values lose")
    void overridesTheServicesOwnValues() {
        StandardEnvironment environment = process(Map.of("elioo.migrate", "watch",
                "elioo.messaging.enabled", "true", "elioo.flags.enabled", "true", "elioo.audit.enabled", "true",
                "spring.liquibase.enabled", "true", "spring.main.web-application-type", "servlet",
                "spring.main.lazy-initialization", "false"));

        assertThat(environment.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(environment.getProperty("spring.main.lazy-initialization")).isEqualTo("true");
        for (String key : KEYS) {
            if (!key.startsWith("spring.main.")) {
                assertThat(environment.getProperty(key)).as(key).isEqualTo("false");
            }
        }
    }
}
