package com.elioo.audit.console;

import java.util.Map;

import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

/**
 * A successful sign-in is one {@code SIGN_IN} row (GUIDE §17). The console has no other login, so every
 * success event is a sign-in. A user without the auditor role adds nothing here: the console refuses them at
 * their first request and records {@code SIGN_IN_REFUSED} then ({@link ConsoleSecurityConfig}). The row is
 * written inside the event, before the sign-in completes: a failed write fails the sign-in.
 *
 * <p>A tenant user's sign-in is a row of their tenant's console stream; the platform-auditor's, and an auditor's of no
 * tenant, of {@code console} ({@link ConsoleScope#rowTenant(Authentication, boolean)}). A user of a removed tenant is
 * refused: their {@code SIGN_IN_REFUSED} row is in {@code console}, and the sign-in fails with {@value #TENANT_REMOVED},
 * which the console's sign-in failure answers 401.
 */
public class SignInAuditListener {

    static final String TENANT_REMOVED = "tenant_removed";

    private final ConsoleAuditor auditor;
    private final boolean tenancy;

    public SignInAuditListener(ConsoleAuditor auditor, boolean tenancy) {
        this.auditor = auditor;
        this.tenancy = tenancy;
    }

    @EventListener
    public void onSignIn(AuthenticationSuccessEvent event) {
        Authentication authentication = event.getAuthentication();
        if (ConsoleActors.isAuditor(authentication, tenancy)) {
            try {
                auditor.record(ConsoleAuditor.Action.SIGN_IN, ConsoleScope.rowTenant(authentication, tenancy),
                        ConsoleActors.actor(authentication), ConsoleActors.roles(authentication), null, Map.of());
            } catch (RemovedTenantException removed) {
                throw new OAuth2AuthenticationException(new OAuth2Error(TENANT_REMOVED));
            }
        }
    }
}
