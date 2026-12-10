package com.elioo.gateway.tenant;

import java.net.URI;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver;
import org.springframework.web.reactive.function.client.WebClient;

import com.elioo.gateway.auth.TokenCheck;
import com.elioo.gateway.auth.keycloak.KeycloakAuthConfig;
import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.auth.keycloak.KeycloakProperties;
import com.elioo.gateway.auth.keycloak.KnownRealms;
import com.elioo.gateway.auth.keycloak.RealmTokenCheck;
import com.elioo.gateway.auth.keycloak.Rfc7662TokenCheck;
import com.elioo.gateway.core.security.SecurityErrorWriter;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.limit.LimitProperties;
import com.elioo.gateway.limit.RateLayers;
import com.elioo.gateway.limit.TenantRateLimitFilter;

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

    /** The realms this gateway serves and trusts: the configured one and every tenant realm not removed. */
    @Bean
    KnownRealms knownRealms(ObjectProvider<KeycloakEndpoints> keycloak, TenantDirectory directory) {
        KeycloakEndpoints k = keycloak.getIfAvailable();
        return realm -> k != null && (realm.equals(k.realm()) || directory.knownRealm(realm));
    }

    /**
     * The provider's check under tenancy: each token is asked of the realm its issuer names, as the same
     * gateway client in every realm, and a removed tenant's organization is refused without a call.
     * {@code TokenCheckConfig} wraps it in the one {@code auth-server} breaker.
     */
    @Bean
    @ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
    TokenCheck providerTokenCheck(WebClient introspectionClient, KeycloakEndpoints shared, KeycloakProperties k,
            KnownRealms realms, TenantDirectory directory) {
        return new RealmTokenCheck(shared, realms, directory::removedOrganization, realm -> {
            KeycloakEndpoints endpoints = shared.forRealm(realm);
            return new Rfc7662TokenCheck(introspectionClient, endpoints, k.clientId(), k.clientSecret(),
                    KeycloakAuthConfig.preCheck(endpoints, introspectionClient), true);
        });
    }

    /** The shared realm's name is the one the gateway's own Keycloak settings name; it is the realm of organization tokens. */
    @Bean
    TenantResolver tenantResolver(TenantDirectory directory, KeycloakEndpoints shared) {
        return new TenantResolver(directory, shared.realm(), shared);
    }

    @Bean
    TenantGate tenantGate(TenantResolver resolver, MeterRegistry meters) {
        return new DirectoryTenantGate(resolver, meters);
    }

    @Bean
    TenantHeaderFilter tenantHeaderFilter() {
        return new TenantHeaderFilter();
    }

    @Bean
    TenantRouteFilter tenantRouteFilter(TenantDirectory directory, RouteGroups groups, SecurityErrorWriter writer) {
        return new TenantRouteFilter(directory, groups, writer);
    }

    /** Web sign-in to the realm the host names (R18), in place of the one {@code keycloak} registration. */
    @Bean
    @ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
    ReactiveClientRegistrationRepository clientRegistrations(KeycloakProperties k, KeycloakEndpoints shared,
            TenantDirectory directory, RouteGroups groups) {
        return new TenantClientRegistrations(k, shared, directory, groups);
    }

    @Bean
    @ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
    ServerOAuth2AuthorizationRequestResolver authorizationRequestResolver(
            ReactiveClientRegistrationRepository clientRegistrations, TenancyProperties properties) {
        return new TenantAuthorizationRequestResolver(clientRegistrations, properties.signIn().tenantCodePage());
    }

    /** The tenant rate layer, between the IP layers and the user layer. */
    @Bean
    TenantRateLimitFilter tenantRateLimitFilter(RateLayers layers, Refusals refusals, LimitProperties limits) {
        return new TenantRateLimitFilter(layers, refusals, limits);
    }
}
