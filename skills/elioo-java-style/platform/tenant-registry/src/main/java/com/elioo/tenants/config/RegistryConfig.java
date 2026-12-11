package com.elioo.tenants.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@link RegistryProperties} in the service run only. The migrate run mode has no tenant settings (no
 * databases to provision, no Keycloak): it needs the migration owner's credentials and nothing else, and a
 * required, validated setting must not stop it.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
@EnableConfigurationProperties(RegistryProperties.class)
class RegistryConfig {
}
