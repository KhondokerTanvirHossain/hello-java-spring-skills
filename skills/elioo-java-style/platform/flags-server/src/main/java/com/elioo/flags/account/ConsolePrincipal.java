package com.elioo.flags.account;

import java.util.List;

import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;

/**
 * The signed-in console user as sign-in read the row (§6.2): its name, its one role and the
 * credentials version of the password sign-in checked. {@link #stampSession()} copies that version
 * into the session at sign-in; {@link AccountStateFilter} ends a session whose copy is not the row's,
 * so a password change, a reset or a disable signs out the account's other sessions.
 *
 * <p>Equal to another by username only, as {@link User} is: it is the same account.
 */
public final class ConsolePrincipal extends User {

    /** The session attribute that holds the credentials version the session signed in with. */
    static final String SESSION_VERSION = ConsolePrincipal.class.getName() + ".credentialsVersion";

    private final long credentialsVersion;

    ConsolePrincipal(ConsoleUser user, boolean locked, String role) {
        super(user.username(), user.passwordHash(), user.enabled(), true, true, !locked,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        this.credentialsVersion = user.credentialsVersion();
    }

    public long credentialsVersion() {
        return credentialsVersion;
    }

    /** Runs at sign-in, before the session id changes (which keeps the attribute). */
    public static SessionAuthenticationStrategy stampSession() {
        return (authentication, request, response) -> {
            if (authentication.getPrincipal() instanceof ConsolePrincipal principal) {
                stamp(request.getSession(), principal.credentialsVersion);
            }
        };
    }

    /** Records the version this session holds: at sign-in, and when the session changes its own password. */
    static void stamp(HttpSession session, long version) {
        session.setAttribute(SESSION_VERSION, version);
    }

    /** The version this session signed in with; null for a session that never went through sign-in. */
    static Long stampOf(HttpSession session) {
        return session.getAttribute(SESSION_VERSION) instanceof Long version ? version : null;
    }
}
