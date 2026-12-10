package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The export wiring's watch condition reads {@code elioo.migrate} as {@code MigrateMode} does (P51, R21): a watch is a
 * watch whatever its case and surrounding spaces, so the export commands' listener starts with every watch.
 */
@DisplayName("TenantExportConfig")
class TenantExportConfigTest {

    /** A bean present exactly when the export wiring's watch condition holds. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnExpression(TenantExportConfig.WATCH)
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
    @ValueSource(strings = {"", "deploy"})
    @DisplayName("no run mode, or deploy, is no watch")
    void deployOrNothingIsNoWatch(String value) {
        contexts.withPropertyValues("elioo.migrate=" + value)
                .run(context -> assertThat(context).doesNotHaveBean("watching"));
    }
}
