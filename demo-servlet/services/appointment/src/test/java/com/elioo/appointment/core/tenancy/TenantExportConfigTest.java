package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import com.elioo.appointment.core.migrate.RunMode;

/**
 * The export wiring's watch condition reads {@code elioo.migrate} as {@code MigrateMode} does (P51, R21): a watch is a
 * watch whatever its case and surrounding spaces, so the export commands' listener starts with every watch.
 */
@DisplayName("TenantExportConfig")
class TenantExportConfigTest {

    /** A bean present exactly when the export wiring's watch condition holds. */
    @Configuration(proxyBeanMethods = false)
    @Conditional(RunMode.Watch.class)
    static class OnWatch {

        @Bean
        String watching() {
            return "watching";
        }
    }

    private final ApplicationContextRunner contexts = new ApplicationContextRunner().withUserConfiguration(OnWatch.class);

    @ParameterizedTest
    @ValueSource(strings = {"watch", "WATCH", " Watch "})
    @DisplayName("a watch in any case, with spaces around it, is a watch")
    void watchIsReadAsMigrateModeReadsIt(String value) {
        contexts.withPropertyValues("elioo.migrate=" + value)
                .run(context -> assertThat(context).hasBean("watching"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "deploy", "watch's"})
    @DisplayName("no run mode, deploy, or a value with a quote in it is no watch, and no error")
    void deployOrNothingIsNoWatch(String value) {
        contexts.withPropertyValues("elioo.migrate=" + value)
                .run(context -> assertThat(context).doesNotHaveBean("watching"));
    }
}
