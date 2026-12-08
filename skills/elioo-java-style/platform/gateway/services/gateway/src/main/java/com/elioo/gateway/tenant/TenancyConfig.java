package com.elioo.gateway.tenant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.micrometer.core.instrument.MeterRegistry;

/** The tenancy beans. None of them exists unless {@code elioo.tenancy.enabled=true}. */
@Configuration
@EnableConfigurationProperties(TenancyProperties.class)
@ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "true")
public class TenancyConfig {

    @Bean
    TenantDirectory tenantDirectory(MeterRegistry meters) {
        return new TenantDirectory(meters);
    }

    @Bean
    @ConditionalOnProperty(name = "elioo.gateway.tenancy.feed-enabled", havingValue = "true", matchIfMissing = true)
    TenantFeed tenantFeed(TenancyProperties properties, TenantDirectory directory, MeterRegistry meters) {
        return new TenantFeed(properties, directory, meters);
    }

    /** The readiness contributor; the bean's name is the indicator's name. */
    @Bean
    TenantRegistryHealthIndicator tenantRegistry(TenantDirectory directory) {
        return new TenantRegistryHealthIndicator(directory);
    }
}
