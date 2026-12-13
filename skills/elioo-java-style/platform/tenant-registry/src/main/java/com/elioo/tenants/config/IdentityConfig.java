package com.elioo.tenants.config;

import java.time.Clock;
import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.tenants.identity.Credentials;
import com.elioo.tenants.identity.DeleteIdentityStep;
import com.elioo.tenants.identity.IdentityStep;
import com.elioo.tenants.identity.KeycloakAdmin;
import com.elioo.tenants.identity.OverlayRunner;
import com.elioo.tenants.identity.RealmHostsSync;
import com.elioo.tenants.identity.SeedAdminStep;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantStore;

/**
 * The identity steps and the credential hand-over, in the service run only: the migrate run mode talks to no Keycloak.
 * The overlay may run for 10 minutes (it makes one kcadm call after another); nothing else waits that long.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class IdentityConfig {

    private static final Duration OVERLAY_TIMEOUT = Duration.ofMinutes(10);

    @Bean
    KeycloakAdmin keycloakAdmin(RegistryProperties settings, Clock clock) {
        return new KeycloakAdmin(settings.keycloak(), clock);
    }

    @Bean
    OverlayRunner overlayRunner(RegistryProperties settings) {
        return new OverlayRunner(settings.keycloak(), OVERLAY_TIMEOUT);
    }

    @Bean
    IdentityStep identityStep(OverlayRunner overlayRunner, KeycloakAdmin keycloakAdmin, TenantStore tenantStore, RegistryProperties settings) {
        return new IdentityStep(overlayRunner, keycloakAdmin, tenantStore, settings);
    }

    @Bean
    SeedAdminStep seedAdminStep(KeycloakAdmin keycloakAdmin, RegistryProperties settings) {
        return new SeedAdminStep(keycloakAdmin, settings);
    }

    @Bean
    DeleteIdentityStep deleteIdentityStep(KeycloakAdmin keycloakAdmin, RegistryProperties settings) {
        return new DeleteIdentityStep(keycloakAdmin, settings);
    }

    @Bean
    RealmHostsSync realmHostsSync(OverlayRunner overlayRunner, KeycloakAdmin keycloakAdmin, TenantHistory tenantHistory,
            RegistryProperties settings) {
        return new RealmHostsSync(overlayRunner, keycloakAdmin, tenantHistory, settings);
    }

    @Bean
    Credentials credentials(TenantStore tenantStore, StepStore stepStore, TenantHistory tenantHistory, KeycloakAdmin keycloakAdmin,
            RegistryProperties settings) {
        return new Credentials(tenantStore, stepStore, tenantHistory, keycloakAdmin, settings);
    }
}
