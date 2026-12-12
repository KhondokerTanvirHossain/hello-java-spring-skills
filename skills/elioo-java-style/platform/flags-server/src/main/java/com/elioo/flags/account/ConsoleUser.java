package com.elioo.flags.account;

import java.time.Instant;
import java.util.UUID;

/**
 * A console account (§6.2), as stored in {@code flags.console_user}. {@link #toString()} leaves
 * the hash out.
 *
 * @param id                 UUIDv7 the application assigned
 * @param username           the sign-in name, lower case
 * @param passwordHash       bcrypt hash (cost 12); never the password
 * @param enabled            false: the account cannot sign in
 * @param mustChangePassword true: the password is temporary
 * @param failedAttempts     failed sign-ins since the last success or lock
 * @param lockedUntil        locked until this time; null when not locked
 * @param credentialsVersion moves on each password change, reset and disable; a session signed in
 *                           at an older value is ended ({@link AccountStateFilter})
 */
public record ConsoleUser(UUID id, String username, String passwordHash, boolean enabled,
        boolean mustChangePassword, int failedAttempts, Instant lockedUntil, long credentialsVersion) {

    @Override
    public String toString() {
        return "ConsoleUser[id=" + id + ", username=" + username + ", enabled=" + enabled
                + ", mustChangePassword=" + mustChangePassword + ", failedAttempts=" + failedAttempts
                + ", lockedUntil=" + lockedUntil + ", credentialsVersion=" + credentialsVersion + "]";
    }
}
