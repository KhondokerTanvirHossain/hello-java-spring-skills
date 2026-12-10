package com.elioo.appointment.core.analytics;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** The migrate step that keeps the analytics publication (P52), present only with {@code elioo.analytics.enabled}. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("elioo.analytics.enabled")
@EnableConfigurationProperties(CdcSettings.class)
public class CdcConfig {

    /**
     * Tenancy means tenant schemas ({@code elioo.tenancy.enabled} with the default {@code schema} isolation); an
     * identity-only service ({@code isolation=rls}) keeps its tables in one schema.
     */
    @Bean
    CdcMigrationStep cdcMigrationStep(CdcSettings settings, Environment environment) {
        boolean tenancy = environment.getProperty("elioo.tenancy.enabled", Boolean.class, false)
                && !"rls".equals(environment.getProperty("elioo.tenancy.isolation", "schema"));
        return new CdcMigrationStep(Allowlist.fromClasspath(), settings, tenancy,
                environment.getProperty("elioo.tenancy.platform-database", ""));
    }
}
