package com.elioo.gateway.tenant;

import java.util.Optional;

import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.server.DefaultServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.keycloak.KeycloakClientRegistrationConfig;
import com.elioo.gateway.edge.GatewayAttributes;

import reactor.core.publisher.Mono;

/**
 * Which realm a web sign-in goes to (R18), decided per request from the host's tenant ({@code TenantRouteFilter} has
 * put it before Spring Security runs):
 * <ul>
 *   <li>{@code /oauth2/authorization/keycloak} on the host of a tenant in mode {@code realm} signs in to that tenant's
 *       realm ({@code tenant-<slug>}); on any other host, to the shared realm.</li>
 *   <li>{@code /oauth2/authorization/tenant-<slug>} asked directly: only on that tenant's own host, or, with the
 *       tenant-code page on, on a host that is no tenant's.</li>
 *   <li>Anything else, or a registration that does not resolve: empty, so the request goes on and ends 404.</li>
 * </ul>
 * The request itself is the default resolver's, with a PKCE challenge (S256), as without tenancy.
 */
public final class TenantAuthorizationRequestResolver implements ServerOAuth2AuthorizationRequestResolver {

    private static final String KEYCLOAK = KeycloakClientRegistrationConfig.REGISTRATION_ID;

    private final ReactiveClientRegistrationRepository registrations;
    private final boolean tenantCodePage;
    private final DefaultServerOAuth2AuthorizationRequestResolver delegate;
    private final ServerWebExchangeMatcher matcher = new PathPatternParserServerWebExchangeMatcher(
            DefaultServerOAuth2AuthorizationRequestResolver.DEFAULT_AUTHORIZATION_REQUEST_PATTERN);

    public TenantAuthorizationRequestResolver(ReactiveClientRegistrationRepository registrations,
            boolean tenantCodePage) {
        this.registrations = registrations;
        this.tenantCodePage = tenantCodePage;
        this.delegate = new DefaultServerOAuth2AuthorizationRequestResolver(registrations);
        this.delegate.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
    }

    @Override
    public Mono<OAuth2AuthorizationRequest> resolve(ServerWebExchange exchange) {
        return matcher.matches(exchange)
                .filter(ServerWebExchangeMatcher.MatchResult::isMatch)
                .mapNotNull(match -> (String) match.getVariables()
                        .get(DefaultServerOAuth2AuthorizationRequestResolver.DEFAULT_REGISTRATION_ID_URI_VARIABLE_NAME))
                .flatMap(id -> resolve(exchange, id));
    }

    @Override
    public Mono<OAuth2AuthorizationRequest> resolve(ServerWebExchange exchange, String clientRegistrationId) {
        TenantRecord hostTenant = exchange.getAttribute(GatewayAttributes.HOST_TENANT);
        return Mono.justOrEmpty(choose(clientRegistrationId, Optional.ofNullable(hostTenant)))
                // The default resolver answers 400 for an id that does not resolve: here it is 404 like any other.
                .filterWhen(id -> registrations.findByRegistrationId(id).hasElement())
                .flatMap(id -> delegate.resolve(exchange, id));
    }

    private Optional<String> choose(String asked, Optional<TenantRecord> hostTenant) {
        if (KEYCLOAK.equals(asked)) {
            return Optional.of(hostTenant.filter(tenant -> tenant.modes().contains(TenantMode.REALM))
                    .map(tenant -> TenantClientRegistrations.PREFIX + tenant.id())
                    .orElse(KEYCLOAK));
        }
        Optional<String> slug = TenantClientRegistrations.slugOf(asked);
        if (slug.isEmpty()) {
            return Optional.empty();
        }
        boolean allowed = hostTenant.map(tenant -> tenant.id().equals(slug.get())).orElse(tenantCodePage);
        return allowed ? Optional.of(asked) : Optional.empty();
    }
}
