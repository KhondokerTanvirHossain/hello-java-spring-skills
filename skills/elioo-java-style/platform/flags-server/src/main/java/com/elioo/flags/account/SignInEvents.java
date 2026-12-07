package com.elioo.flags.account;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationFailureDisabledEvent;
import org.springframework.security.authentication.event.AuthenticationFailureLockedEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.audit.ActorType;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.audit.TargetType;

/**
 * Sign-ins and sign-outs (§6.2, §5.7), from Spring Security's authentication events and the logout
 * handler. Each writes a {@code SIGN_IN} row:
 * <ul>
 *   <li>a success clears the failure count and any lock: {@code SIGN_IN};</li>
 *   <li>a wrong password adds one failure: {@code SIGN_IN_FAILED}; the
 *       {@value #MAX_FAILURES}th in a row locks the account for {@link #LOCK_FOR}: {@code LOCKED};</li>
 *   <li>an attempt on a locked or disabled account: {@code SIGN_IN_FAILED} with that reason;</li>
 *   <li>a sign-out: {@code SIGN_OUT}.</li>
 * </ul>
 * A failure's actor is the server: the name was typed by whoever tried, and is only the target,
 * lower-cased, cut to {@value #MAX_TARGET} characters, with control characters as {@code _}.
 */
@Component
public class SignInEvents implements LogoutHandler {

    static final int MAX_FAILURES = 5;
    static final Duration LOCK_FOR = Duration.ofMinutes(15);
    static final int MAX_TARGET = 64;

    private static final Logger LOG = LoggerFactory.getLogger(SignInEvents.class);

    private final ConsoleUsers users;
    private final AuditTrail audit;
    private final Clock clock;

    public SignInEvents(ConsoleUsers users, AuditTrail audit, Clock clock) {
        this.users = users;
        this.audit = audit;
        this.clock = clock;
    }

    @EventListener
    @Transactional
    public void succeeded(AuthenticationSuccessEvent event) {
        String name = event.getAuthentication().getName();
        users.recordSuccess(name);
        audit.record(new Actor(name, ActorType.USER), "SIGN_IN", TargetType.SIGN_IN, name, null, null);
    }

    @EventListener
    @Transactional
    public void wrongPassword(AuthenticationFailureBadCredentialsEvent event) {
        String target = target(event);
        int failures = users.recordFailure(target);
        audit.record(Actor.SYSTEM, "SIGN_IN_FAILED", TargetType.SIGN_IN, target, null, reason("BAD_CREDENTIALS"));
        if (failures >= MAX_FAILURES) {
            Instant until = Instant.now(clock).plus(LOCK_FOR);
            users.lock(target, until);
            audit.record(Actor.SYSTEM, "LOCKED", TargetType.SIGN_IN, target, null, Map.of("lockedUntil", until.toString()));
            LOG.warn("Console account locked after {} failed sign-ins, for {}", failures, LOCK_FOR);
        }
    }

    @EventListener
    @Transactional
    public void locked(AuthenticationFailureLockedEvent event) {
        audit.record(Actor.SYSTEM, "SIGN_IN_FAILED", TargetType.SIGN_IN, target(event), null, reason("LOCKED"));
    }

    @EventListener
    @Transactional
    public void disabled(AuthenticationFailureDisabledEvent event) {
        audit.record(Actor.SYSTEM, "SIGN_IN_FAILED", TargetType.SIGN_IN, target(event), null, reason("DISABLED"));
    }

    /** Runs in the logout filter, before the session ends: a request with no one signed in writes nothing. */
    @Override
    public void logout(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        if (authentication == null || authentication.getName() == null) {
            return;
        }
        String name = authentication.getName();
        audit.record(new Actor(name, ActorType.USER), "SIGN_OUT", TargetType.SIGN_IN, name, null, null);
    }

    private static Map<String, String> reason(String reason) {
        return Map.of("reason", reason);
    }

    /** The name as typed, safe to store: lower case, control characters as {@code _}, at most {@value #MAX_TARGET} characters. */
    static String target(AbstractAuthenticationFailureEvent event) {
        String typed = event.getAuthentication().getName();
        StringBuilder safe = new StringBuilder();
        String lower = typed == null ? "" : typed.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length() && safe.length() < MAX_TARGET; i++) {
            char c = lower.charAt(i);
            if (Character.isHighSurrogate(c) && safe.length() == MAX_TARGET - 1) {
                break;
            }
            safe.append(Character.isISOControl(c) ? '_' : c);
        }
        return safe.toString();
    }
}
