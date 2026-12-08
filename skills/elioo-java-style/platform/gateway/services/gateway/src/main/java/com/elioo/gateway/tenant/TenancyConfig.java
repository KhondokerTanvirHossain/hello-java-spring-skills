package com.elioo.gateway.tenant;

import java.net.URI;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.gateway.auth.keycloak.KeycloakProperties;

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

    /** The route groups; a mistake in them stops the gateway. The base URL's host is Keycloak systems' public address. */
    @Bean
    RouteGroups routeGroups(TenancyProperties properties, ObjectProvider<KeycloakProperties> keycloak) {
        KeycloakProperties k = keycloak.getIfAvailable();
        URI baseUrl = k == null ? null : k.publicBaseUrl();
        return new RouteGroups(properties.groups(), baseUrl);
    }

    @Bean
    TenantHeaderFilter tenantHeaderFilter() {
        return new TenantHeaderFilter();
    }

    @Bean
    TenantRouteFilter tenantRouteFilter(TenantDirectory directory, RouteGroups groups) {
        return new TenantRouteFilter(directory, groups);
    }
}
