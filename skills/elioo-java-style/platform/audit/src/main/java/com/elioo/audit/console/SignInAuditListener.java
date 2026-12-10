package com.elioo.audit.console;

import java.util.Map;

import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.Authentication;

/**
 * A successful sign-in is one {@code SIGN_IN} row (GUIDE §17). The console has no other login, so every
 * success event is a sign-in. A user without the auditor role adds nothing here: the console refuses them at
 * their first request and records {@code SIGN_IN_REFUSED} then ({@link ConsoleSecurityConfig}). The row is
 * written inside the event, before the sign-in completes: a failed write fails the sign-in.
 */
public class SignInAuditListener {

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
            auditor.record(ConsoleAuditor.Action.SIGN_IN, ConsoleActors.actor(authentication),
                    ConsoleActors.roles(authentication), null, Map.of());
        }
    }
}
