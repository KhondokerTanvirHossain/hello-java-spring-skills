package com.elioo.flags.account;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * The password rules of §6.2: at least {@value #MIN_LENGTH} characters, at most {@value #MAX_BYTES}
 * bytes in UTF-8, not the account name (whatever its case), and, on a change, not the current
 * password. bcrypt reads no further than {@value #MAX_BYTES} bytes, so a longer password is refused
 * rather than cut short without anyone knowing. No message ever contains the password.
 */
@Component
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 12;
    /** bcrypt reads no further. */
    public static final int MAX_BYTES = 72;

    static final String TOO_SHORT = "The password needs at least " + MIN_LENGTH + " characters.";
    static final String TOO_LONG = "The password is longer than " + MAX_BYTES
            + " bytes (UTF-8); bcrypt would ignore the rest. Use fewer characters, or fewer accented letters and symbols.";
    static final String IS_USERNAME = "The password must not be the account name.";
    static final String IS_CURRENT = "The new password must differ from the current one.";

    /**
     * What is wrong with {@code password} for the account {@code username}; empty when it is fine.
     * {@code current} is the password it replaces, or null when there is none (a new account, a reset).
     */
    public List<String> violations(String username, String password, String current) {
        List<String> violations = new ArrayList<>();
        String candidate = password == null ? "" : password;
        if (candidate.codePointCount(0, candidate.length()) < MIN_LENGTH) {
            violations.add(TOO_SHORT);
        }
        if (candidate.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            violations.add(TOO_LONG);
        }
        if (username != null && candidate.equalsIgnoreCase(username.strip())) {
            violations.add(IS_USERNAME);
        }
        if (current != null && candidate.equals(current)) {
            violations.add(IS_CURRENT);
        }
        return List.copyOf(violations);
    }
}
