package com.elioo.gateway.tenant;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.OidcScopes;

import com.elioo.gateway.auth.keycloak.KeycloakClientRegistrationConfig;
import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.auth.keycloak.KeycloakProperties;

import reactor.core.publisher.Mono;

/**
 * The gateway's registrations under tenancy (R18):
 * <ul>
 *   <li>{@code keycloak}: the shared realm, with today's redirect URI. Its scopes are {@code openid}, plus
 *       {@code organization} when some route group is in organization mode, so that Keycloak asks which one.</li>
 *   <li>{@code tenant-<slug>}: the tenant's own realm, while the tenant has mode {@code realm}, is not
 *       {@code removed}, and owns its realm alone (a realm two records claim resolves to nobody). The redirect URI
 *       is the request's own host: {@code <scheme>://{baseHost}{basePort}/login/oauth2/code/tenant-<slug>}, where the
 *       scheme is the public base URL's, since TLS ends at the ingress.</li>
 *   <li>anything else: none.</li>
 * </ul>
 * A tenant's registration is built afresh on each lookup from the directory's current record, so it follows the
 * registry at once and nothing is cached: an id nobody owns costs one map lookup and leaves nothing behind.
 */
public final class TenantClientRegistrations implements ReactiveClientRegistrationRepository {

    /** The prefix of a tenant's registration id; the rest is its slug. */
    public static final String PREFIX = "tenant-";

    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{1,30}");
    private static final int SLUG_MAX = 31;
    private static final String ORGANIZATION_SCOPE = "organization";

    private final KeycloakProperties properties;
    private final KeycloakEndpoints shared;
    private final TenantDirectory directory;
    private final ClientRegistration keycloak;
    private final String tenantRedirectUri;

    public TenantClientRegistrations(KeycloakProperties p, KeycloakEndpoints shared, TenantDirectory directory,
            RouteGroups groups) {
        this.properties = p;
        this.shared = shared;
        this.directory = directory;
        Set<String> scopes = new LinkedHashSet<>(List.of(OidcScopes.OPENID));
        if (groups.anyMode(TenantMode.ORGANIZATION)) {
            scopes.add(ORGANIZATION_SCOPE);
        }
        this.keycloak = KeycloakClientRegistrationConfig.registration(KeycloakClientRegistrationConfig.REGISTRATION_ID,
                p, shared, KeycloakClientRegistrationConfig.sharedRedirectUri(p), scopes);
        this.tenantRedirectUri = p.publicBaseUrl().getScheme()
                + "://{baseHost}{basePort}/login/oauth2/code/{registrationId}";
    }

    @Override
    public Mono<ClientRegistration> findByRegistrationId(String registrationId) {
        if (KeycloakClientRegistrationConfig.REGISTRATION_ID.equals(registrationId)) {
            return Mono.just(keycloak);
        }
        return Mono.justOrEmpty(slugOf(registrationId)
                .flatMap(directory::bySlug)
                .filter(record -> record.status() != TenantStatus.REMOVED && signsInByRealm(record, directory, shared.realm()))
                .map(this::registration));
    }

    /** The slug a {@code tenant-<slug>} id names, when it is one; any other string is empty, at the cost of a length check. */
    static Optional<String> slugOf(String registrationId) {
        if (registrationId == null || !registrationId.startsWith(PREFIX)
                || registrationId.length() > PREFIX.length() + SLUG_MAX) {
            return Optional.empty();
        }
        String slug = registrationId.substring(PREFIX.length());
        return SLUG.matcher(slug).matches() ? Optional.of(slug) : Optional.empty();
    }

    /**
     * The tenant signs in to a realm of its own: mode {@code realm}, a realm named that is not the shared realm, and
     * no other record claiming it.
     */
    static boolean signsInByRealm(TenantRecord record, TenantDirectory directory, String sharedRealm) {
        String realm = record.identity().realm();
        return record.modes().contains(TenantMode.REALM) && realm != null && !realm.equals(sharedRealm)
                && directory.byRealm(realm).map(owner -> owner.id().equals(record.id())).orElse(false);
    }

    private ClientRegistration registration(TenantRecord record) {
        return KeycloakClientRegistrationConfig.registration(PREFIX + record.id(), properties,
                shared.forRealm(record.identity().realm()), tenantRedirectUri, Set.of(OidcScopes.OPENID));
    }
}
