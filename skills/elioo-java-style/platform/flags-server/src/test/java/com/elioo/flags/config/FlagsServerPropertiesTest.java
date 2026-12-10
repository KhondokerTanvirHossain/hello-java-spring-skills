package com.elioo.flags.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code elioo.flags-server.*} (P47, §5.8): the tokens a service presents, and what the server shows of them. */
@DisplayName("FlagsServerProperties")
class FlagsServerPropertiesTest {

    private static final String READ_1 = "r".repeat(40);
    private static final String READ_2 = "s".repeat(40);
    private static final String REGISTER = "t".repeat(40);
    private static final FlagsServerProperties.BootstrapAdmin ADMIN =
            new FlagsServerProperties.BootstrapAdmin("admin", "first-password-123");
    private static final Duration THIRTY_DAYS = Duration.ofDays(30);

    private static FlagsServerProperties properties(List<String> readTokens, List<String> registerTokens) {
        return new FlagsServerProperties(readTokens, registerTokens, ADMIN, THIRTY_DAYS);
    }

    @Test
    @DisplayName("each list takes one or two tokens, so a token can rotate")
    void oneOrTwoTokensPerList() {
        assertThat(properties(List.of(READ_1), List.of(REGISTER)).readTokens()).containsExactly(READ_1);
        assertThat(properties(List.of(READ_1, READ_2), List.of(REGISTER)).readTokens())
                .containsExactly(READ_1, READ_2);
        assertThatThrownBy(() -> properties(List.of(), List.of(REGISTER)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.read-tokens");
        assertThatThrownBy(() -> properties(List.of(READ_1), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.register-tokens");
    }

    @Test
    @DisplayName("three tokens in one list are refused")
    void threeTokensRefused() {
        assertThatThrownBy(() -> properties(List.of(READ_1, READ_2, "u".repeat(40)), List.of(REGISTER)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.read-tokens");
    }

    @Test
    @DisplayName("a blank token, or one under 32 characters, is refused, and the message never shows it")
    void blankOrShortTokenRefused() {
        String shortToken = "v".repeat(31);

        assertThatThrownBy(() -> properties(List.of(READ_1, " "), List.of(REGISTER)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.read-tokens");
        assertThatThrownBy(() -> properties(List.of(READ_1), List.of(shortToken)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.register-tokens")
                .hasMessageContaining("32")
                .message().doesNotContain(shortToken);
        assertThat(properties(List.of("w".repeat(32)), List.of(REGISTER)).readTokens()).hasSize(1);
    }

    @Test
    @DisplayName("one token in both lists is refused: a read token must never register")
    void sameTokenInBothListsRefused() {
        assertThatThrownBy(() -> properties(List.of(READ_1, READ_2), List.of(READ_2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.read-tokens")
                .hasMessageContaining("elioo.flags-server.register-tokens")
                .message().doesNotContain(READ_2);
    }

    @Test
    @DisplayName("toString shows *** for every token and never the bootstrap password")
    void toStringNeverShowsATokenOrThePassword() {
        String text = properties(List.of(READ_1, READ_2), List.of(REGISTER)).toString();

        assertThat(text).doesNotContain(READ_1, READ_2, REGISTER, "first-password-123")
                .contains("***", "admin", "PT720H");
        assertThat(ADMIN.toString()).doesNotContain("first-password-123").contains("admin", "***");
    }

    @Test
    @DisplayName("stale-after is required")
    void staleAfterIsRequired() {
        FlagsServerProperties missing = new FlagsServerProperties(List.of(READ_1), List.of(REGISTER), ADMIN, null);

        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            assertThat(factory.getValidator().validate(missing))
                    .extracting(violation -> violation.getPropertyPath().toString())
                    .containsExactly("staleAfter");
        }
    }

    private static final String TENANT = "x".repeat(40);

    @Test
    @DisplayName("tenant tokens are optional: none, one or two; the old constructor has none")
    void tenantTokensOptional() {
        assertThat(properties(List.of(READ_1), List.of(REGISTER)).tenantTokens()).isEmpty();
        assertThat(new FlagsServerProperties(List.of(READ_1), List.of(REGISTER), null, ADMIN, THIRTY_DAYS)
                .tenantTokens()).isEmpty();
        assertThat(withTenant(List.of(TENANT)).tenantTokens()).containsExactly(TENANT);
        assertThat(withTenant(List.of(TENANT, "y".repeat(32))).tenantTokens()).hasSize(2);
        assertThatThrownBy(() -> withTenant(List.of(TENANT, "y".repeat(32), "z".repeat(32))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.tenant-tokens");
        assertThatThrownBy(() -> withTenant(List.of("tiny-secret-value")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.tenant-tokens")
                .message().doesNotContain("tiny-secret-value");
    }

    @Test
    @DisplayName("a tenant token that is also a read or register token is refused, and the message never shows it")
    void tenantTokenInAnotherListRefused() {
        assertThatThrownBy(() -> withTenant(List.of(READ_2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.tenant-tokens")
                .message().doesNotContain(READ_2);
        assertThatThrownBy(() -> withTenant(List.of(TENANT, REGISTER)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.flags-server.tenant-tokens")
                .message().doesNotContain(REGISTER);
    }

    @Test
    @DisplayName("toString shows *** for every tenant token")
    void toStringMasksTenantTokens() {
        String text = withTenant(List.of(TENANT)).toString();

        assertThat(text).doesNotContain(TENANT).contains("tenantTokens=[***]");
    }

    private static FlagsServerProperties withTenant(List<String> tenantTokens) {
        return new FlagsServerProperties(List.of(READ_1, READ_2), List.of(REGISTER), tenantTokens, ADMIN,
                THIRTY_DAYS);
    }
}
