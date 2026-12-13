package com.elioo.flags.account;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.audit.TargetType;

/**
 * Changes to the console accounts (§6.2). Each runs in one transaction with its audit row (actor
 * {@link Actor#current()}, target type {@code ACCOUNT}, target the username), whose before and after
 * never hold a password or a hash. A change the rules refuse throws {@link Refused}, which names what
 * is wrong and nothing else; nothing is written then.
 *
 * <p>Disabling takes a lock on every enabled account first, so two people disabling each other at
 * the same moment cannot leave the console with nobody able to sign in: the second sees the first's
 * change and is refused.
 */
@Service
public class AccountService {

    /** A username: lower case, 3 to 64 characters. The table's {@code CHECK} is the same. */
    public static final Pattern USERNAME = Pattern.compile("^[a-z0-9._-]{3,64}$");

    static final String BAD_NAME = "An account name has 3 to 64 characters, each a lower-case letter, a digit, "
            + "a dot, an underscore or a hyphen.";
    static final String NO_SUCH_ACCOUNT = "There is no such account.";
    static final String WRONG_CURRENT = "The current password is wrong.";
    static final String OWN_ACCOUNT = "You cannot disable your own account.";
    static final String LAST_ENABLED = "This is the last enabled account and cannot be disabled: enable another "
            + "account first.";
    static final String ACTOR_DISABLED = "Your account is disabled.";

    private static final Logger LOG = LoggerFactory.getLogger(AccountService.class);

    private final ConsoleUsers users;
    private final PasswordEncoder encoder;
    private final PasswordPolicy policy;
    private final AuditTrail audit;

    public AccountService(ConsoleUsers users, PasswordEncoder encoder, PasswordPolicy policy, AuditTrail audit) {
        this.users = users;
        this.encoder = encoder;
        this.policy = policy;
        this.audit = audit;
    }

    /** A new, enabled account whose temporary password must be changed at its first sign-in. */
    @Transactional
    public ConsoleUser create(String username, String temporaryPassword) {
        String name = username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
        List<String> violations = new ArrayList<>();
        if (!USERNAME.matcher(name).matches()) {
            violations.add(BAD_NAME);
        }
        violations.addAll(policy.violations(name, temporaryPassword, null));
        refuseIf(violations);
        if (users.findByUsername(name).isPresent()) {
            throw new Refused(List.of(exists(name)));
        }
        Actor actor = Actor.current();
        ConsoleUser created;
        try {
            created = users.create(name, encoder.encode(temporaryPassword), true, actor.name());
        } catch (DuplicateKeyException createdMeanwhile) {
            throw new Refused(List.of(exists(name)));
        }
        audit.record(actor, "ACCOUNT_CREATE", TargetType.ACCOUNT, name, null, AccountState.of(created));
        LOG.info("Console account created: id={}", created.id());
        return created;
    }

    /**
     * The signed-in person's own change: the current password must match; the new one is no longer
     * temporary. Returns the account's new credentials version: the account's other sessions end, and
     * the caller's session keeps working by taking this version.
     */
    @Transactional
    public long changeOwnPassword(String username, String current, String next) {
        ConsoleUser user = users.findByUsername(username).flatMap(found -> users.lockById(found.id()))
                .orElseThrow(() -> new Refused(List.of(NO_SUCH_ACCOUNT)));
        if (current == null || !encoder.matches(current, user.passwordHash())) {
            throw new Refused(List.of(WRONG_CURRENT));
        }
        refuseIf(policy.violations(user.username(), next, current));
        long version = users.setPassword(user.id(), encoder.encode(next), false);
        AccountState before = AccountState.of(user);
        audit.record(Actor.current(), "PASSWORD_CHANGE", TargetType.ACCOUNT, user.username(), before,
                before.withMustChangePassword(false));
        LOG.info("Console password changed: id={}", user.id());
        return version;
    }

    /**
     * Another person sets a temporary password: it must be changed at the next sign-in, the account is
     * unlocked, and its open sessions end.
     */
    @Transactional
    public void resetPassword(UUID id, String temporaryPassword) {
        ConsoleUser user = users.lockById(id).orElseThrow(() -> new Refused(List.of(NO_SUCH_ACCOUNT)));
        refuseIf(policy.violations(user.username(), temporaryPassword, null));
        users.resetPassword(id, encoder.encode(temporaryPassword));
        AccountState before = AccountState.of(user);
        audit.record(Actor.current(), "PASSWORD_RESET", TargetType.ACCOUNT, user.username(), before,
                new AccountState(user.username(), user.enabled(), true, 0, null));
        LOG.info("Console password reset: id={}", id);
    }

    /**
     * Disables an account, so it cannot sign in and its open sessions end. Refused for the acting
     * person's own account and for the last enabled one. Disabling a disabled account changes nothing.
     */
    @Transactional
    public void disable(UUID id, String actingUsername) {
        List<ConsoleUser> enabled = users.lockEnabled();
        ConsoleUser target = users.lockById(id).orElseThrow(() -> new Refused(List.of(NO_SUCH_ACCOUNT)));
        if (target.username().equals(actingUsername)) {
            throw new Refused(List.of(OWN_ACCOUNT));
        }
        if (!target.enabled()) {
            return;
        }
        if (enabled.size() <= 1) {
            throw new Refused(List.of(LAST_ENABLED));
        }
        if (enabled.stream().noneMatch(user -> user.username().equals(actingUsername))) {
            throw new Refused(List.of(ACTOR_DISABLED));
        }
        users.setEnabled(id, false);
        AccountState before = AccountState.of(target);
        audit.record(Actor.current(), "ACCOUNT_DISABLE", TargetType.ACCOUNT, target.username(), before,
                before.withEnabled(false));
        LOG.info("Console account disabled: id={}", id);
    }

    /** Enables an account again; enabling an enabled account changes nothing. */
    @Transactional
    public void enable(UUID id) {
        ConsoleUser target = users.lockById(id).orElseThrow(() -> new Refused(List.of(NO_SUCH_ACCOUNT)));
        if (target.enabled()) {
            return;
        }
        users.setEnabled(id, true);
        AccountState before = AccountState.of(target);
        audit.record(Actor.current(), "ACCOUNT_ENABLE", TargetType.ACCOUNT, target.username(), before,
                before.withEnabled(true));
        LOG.info("Console account enabled: id={}", id);
    }

    private static String exists(String name) {
        return "An account named " + name + " already exists.";
    }

    private static void refuseIf(List<String> violations) {
        if (!violations.isEmpty()) {
            throw new Refused(violations);
        }
    }

    /** What the rules refused, as sentences for the page; never a password. */
    public static final class Refused extends RuntimeException {

        private final List<String> reasons;

        public Refused(List<String> reasons) {
            super(String.join(" ", reasons));
            this.reasons = List.copyOf(reasons);
        }

        public List<String> reasons() {
            return reasons;
        }
    }

    /** An account as its audit rows show it: never the hash. */
    public record AccountState(String username, boolean enabled, boolean mustChangePassword, int failedAttempts,
            String lockedUntil) {

        static AccountState of(ConsoleUser user) {
            return new AccountState(user.username(), user.enabled(), user.mustChangePassword(), user.failedAttempts(),
                    user.lockedUntil() == null ? null : user.lockedUntil().toString());
        }

        AccountState withEnabled(boolean value) {
            return new AccountState(username, value, mustChangePassword, failedAttempts, lockedUntil);
        }

        AccountState withMustChangePassword(boolean value) {
            return new AccountState(username, enabled, value, failedAttempts, lockedUntil);
        }
    }
}
