package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.elioo.flags.account.ConsoleUser;
import com.elioo.flags.account.ConsoleUserDetailsService;
import com.elioo.flags.account.ConsoleUsers;

@DisplayName("Console accounts")
class ConsoleUsersIntegrationTest extends AbstractFlagsServerTest {

    private static final String NAME = "carol.test";

    @Autowired
    private ConsoleUsers users;
    @Autowired
    private ConsoleUserDetailsService details;
    @Autowired
    private PasswordEncoder encoder;

    @AfterEach
    void removeAccount() {
        ownerJdbc().sql("DELETE FROM flags.console_user WHERE username = :name").param("name", NAME).update();
    }

    @Test
    @DisplayName("an account is stored lower case, found by any case, and listed by name")
    void createFindAndList() {
        ConsoleUser created = users.create("Carol.Test", encoder.encode("some-long-password"), true, "admin");

        assertThat(created.username()).isEqualTo(NAME);
        assertThat(users.findByUsername("CAROL.test")).contains(created);
        assertThat(users.findByUsername("nobody.here")).isEmpty();
        assertThat(users.count()).isGreaterThanOrEqualTo(2);
        assertThat(users.listAll()).extracting(ConsoleUser::username).isSorted().contains(NAME, ADMIN_USERNAME);
        assertThat(created.toString()).doesNotContain(created.passwordHash());
    }

    @Test
    @DisplayName("failures count atomically, a lock resets the count, a success clears the lock")
    void failuresLockAndSuccess() {
        users.create(NAME, encoder.encode("some-long-password"), false, "admin");

        assertThat(users.recordFailure(NAME)).isEqualTo(1);
        assertThat(users.recordFailure(NAME)).isEqualTo(2);
        assertThat(users.recordFailure("nobody.here")).isZero();

        Instant until = Instant.now().plus(Duration.ofMinutes(15));
        users.lock(NAME, until);
        ConsoleUser locked = users.findByUsername(NAME).orElseThrow();
        assertThat(locked.failedAttempts()).isZero();
        assertThat(locked.lockedUntil()).isCloseTo(until, org.assertj.core.api.Assertions.within(1, java.time.temporal.ChronoUnit.MILLIS));

        users.recordFailure(NAME);
        users.recordSuccess(NAME);
        ConsoleUser cleared = users.findByUsername(NAME).orElseThrow();
        assertThat(cleared.failedAttempts()).isZero();
        assertThat(cleared.lockedUntil()).isNull();
    }

    @Test
    @DisplayName("the sign-in service shows a disabled or locked account as such, and an unknown one as not found")
    void detailsReflectAccountState() {
        ConsoleUser user = users.create(NAME, encoder.encode("some-long-password"), false, "admin");
        assertThat(details.loadUserByUsername("Carol.Test")).satisfies(found -> {
            assertThat(found.isEnabled()).isTrue();
            assertThat(found.isAccountNonLocked()).isTrue();
        });

        users.setEnabled(user.id(), false);
        assertThat(details.loadUserByUsername(NAME).isEnabled()).isFalse();
        users.setEnabled(user.id(), true);

        users.lock(NAME, Instant.now().plus(Duration.ofMinutes(15)));
        UserDetails locked = details.loadUserByUsername(NAME);
        assertThat(locked.isAccountNonLocked()).isFalse();

        users.lock(NAME, Instant.now().minusSeconds(60));
        assertThat(details.loadUserByUsername(NAME).isAccountNonLocked()).isTrue();

        assertThatThrownBy(() -> details.loadUserByUsername("nobody.here")).isInstanceOf(UsernameNotFoundException.class);
    }

    @Test
    @DisplayName("a new password replaces the hash and the temporary flag")
    void setPasswordReplacesHash() {
        ConsoleUser user = users.create(NAME, encoder.encode("some-long-password"), true, "admin");
        String replacement = encoder.encode("another-long-password");

        users.setPassword(user.id(), replacement, false);

        ConsoleUser changed = users.findByUsername(NAME).orElseThrow();
        assertThat(changed.passwordHash()).isEqualTo(replacement);
        assertThat(changed.mustChangePassword()).isFalse();
    }
}
