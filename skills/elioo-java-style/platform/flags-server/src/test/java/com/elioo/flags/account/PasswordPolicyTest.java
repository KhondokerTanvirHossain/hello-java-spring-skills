package com.elioo.flags.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Password policy")
class PasswordPolicyTest {

    private static final String USER = "carol.test";

    private final PasswordPolicy policy = new PasswordPolicy();

    @Test
    @DisplayName("at least 12 characters: 11 is refused, 12 is accepted")
    void atLeast12Characters() {
        assertThat(policy.violations(USER, "a".repeat(11), null)).singleElement().asString().contains("12");
        assertThat(policy.violations(USER, "a".repeat(12), null)).isEmpty();
        assertThat(policy.violations(USER, "", null)).isNotEmpty();
        assertThat(policy.violations(USER, null, null)).isNotEmpty();
    }

    @Test
    @DisplayName("the password may not be the account name, whatever its case")
    void notTheUsernameIgnoringCase() {
        assertThat(policy.violations("long.username1", "LONG.Username1", null)).singleElement().asString()
                .contains("account name");
    }

    @Test
    @DisplayName("a new password differs from the current one")
    void newDiffersFromCurrent() {
        assertThat(policy.violations(USER, "same-password-1", "same-password-1")).singleElement().asString()
                .contains("differ");
        assertThat(policy.violations(USER, "other-password-1", "same-password-1")).isEmpty();
    }

    @Test
    @DisplayName("a password over 72 bytes is refused, never truncated: 73 ASCII characters, or 30 euro signs (90 bytes)")
    void passwordOver72BytesIsRefused() {
        String euros = "€".repeat(30);
        assertThat(euros.getBytes(StandardCharsets.UTF_8)).hasSize(90);

        assertThat(policy.violations(USER, "a".repeat(72), null)).isEmpty();
        assertThat(policy.violations(USER, "a".repeat(73), null)).singleElement().asString().contains("72 bytes");
        assertThat(policy.violations(USER, euros, null)).singleElement().asString().contains("72 bytes");
        assertThat(policy.violations(USER, "€".repeat(24), null)).isEmpty();
    }

    @Test
    @DisplayName("no message ever contains the password")
    void messagesNeverContainThePassword() {
        for (String password : List.of("short-pw", "€".repeat(30), "x".repeat(100), "carol.test", "Carol.Test")) {
            List<String> violations = policy.violations(USER, password, password);
            assertThat(violations).isNotEmpty().noneMatch(message -> message.contains(password));
        }
    }
}
