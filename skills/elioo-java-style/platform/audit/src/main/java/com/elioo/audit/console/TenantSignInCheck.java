package com.elioo.audit.console;

import java.util.List;
import java.util.Map;

import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import lombok.extern.slf4j.Slf4j;

/**
 * A sign-in on registration {@code tenant-<slug>} must carry {@code tenant_id = <slug>} in its ID token (R8): the
 * realm's issuer is checked by the registration, and this checks that the realm also says whose it is, so a realm
 * whose mapper is missing or wrong cannot hand an auditor another tenant's console, or a console with none. A
 * mismatch is {@code OAuth2AuthenticationException("tenant_mismatch")}, which fails the sign-in with the console's 401,
 * and one {@code SIGN_IN_REFUSED} row naming the token's subject and the registration, never the claim. The row is in the
 * registration's tenant's console stream: the sign-in was on that tenant's realm (when that tenant was removed, its
 * refusal is in {@code console} instead, and the sign-in fails the same way). Every other registration goes straight to
 * the user service it wraps.
 */
@Slf4j
public final class TenantSignInCheck implements OAuth2UserService<OidcUserRequest, OidcUser> {

    static final String ERROR_CODE = "tenant_mismatch";

    private final OAuth2UserService<OidcUserRequest, OidcUser> delegate;
    private final ConsoleAuditor auditor;

    public TenantSignInCheck(OAuth2UserService<OidcUserRequest, OidcUser> delegate, ConsoleAuditor auditor) {
        this.delegate = delegate;
        this.auditor = auditor;
    }

    @Override
    public OidcUser loadUser(OidcUserRequest request) throws OAuth2AuthenticationException {
        String registrationId = request.getClientRegistration().getRegistrationId();
        if (registrationId.startsWith(KeycloakRegistrations.TENANT_PREFIX)) {
            String slug = registrationId.substring(KeycloakRegistrations.TENANT_PREFIX.length());
            if (!(request.getIdToken().getClaims().get(ConsoleScope.TENANT_CLAIM) instanceof String claim)
                    || !claim.equals(slug)) {
                String subject = request.getIdToken().getSubject();
                // The row first: a sign-in that is refused leaves its trace even when the response is lost.
                try {
                    auditor.record(ConsoleAuditor.Action.SIGN_IN_REFUSED, slug, subject == null ? "unknown" : subject,
                            List.of(), null, Map.of("registration", registrationId, "reason", ERROR_CODE));
                } catch (RemovedTenantException removed) {
                    // The refusal is in console already; the sign-in fails all the same.
                }
                log.warn("Console sign-in refused: {}, registration {}", ERROR_CODE, registrationId);
                throw new OAuth2AuthenticationException(new OAuth2Error(ERROR_CODE));
            }
        }
        return delegate.loadUser(request);
    }
}
