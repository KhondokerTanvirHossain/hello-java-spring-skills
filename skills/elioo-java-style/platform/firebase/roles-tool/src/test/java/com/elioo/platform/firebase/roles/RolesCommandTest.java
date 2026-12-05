package com.elioo.platform.firebase.roles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.google.firebase.ErrorCode;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.UserRecord;

@DisplayName("RolesCommand")
class RolesCommandTest {

    private static final String EMAIL = "a@example.com";
    private static final String UID = "u1";

    private final FirebaseAuth auth = mock(FirebaseAuth.class);
    private final UserRecord user = mock(UserRecord.class);
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final RolesCommand command = new RolesCommand(
            auth,
            new PrintStream(outBytes, true, StandardCharsets.UTF_8),
            new PrintStream(errBytes, true, StandardCharsets.UTF_8));

    @BeforeEach
    void stubUser() throws FirebaseAuthException {
        when(auth.getUserByEmail(EMAIL)).thenReturn(user);
        when(user.getUid()).thenReturn(UID);
        when(user.getCustomClaims()).thenReturn(Map.of());
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Nested
    @DisplayName("set")
    class Set {

        @Test
        @DisplayName("writes the roles trimmed, lower-cased and without duplicates")
        void writesRolesAsLowerCaseList() throws FirebaseAuthException {
            // When
            int code = command.run("set", EMAIL, " Doctor, admin,doctor");

            // Then
            assertThat(code).isZero();
            verify(auth).setCustomUserClaims(UID, Map.of("roles", List.of("doctor", "admin")));
            assertThat(out())
                    .contains("roles of a@example.com (uid u1): doctor,admin")
                    .contains("effective at the user's next token refresh (up to 1 hour) or when the app forces one");
        }

        @Test
        @DisplayName("keeps every other claim")
        void keepsOtherClaims() throws FirebaseAuthException {
            // Given
            when(user.getCustomClaims()).thenReturn(Map.of("tier", "gold", "roles", List.of("patient")));

            // When
            int code = command.run("set", EMAIL, "doctor");

            // Then
            assertThat(code).isZero();
            verify(auth).setCustomUserClaims(UID, Map.of("tier", "gold", "roles", List.of("doctor")));
        }

        @Test
        @DisplayName("refuses a role name outside [a-z][a-z0-9-]*, naming it")
        void refusesBadRoleName() throws FirebaseAuthException {
            assertThat(command.run("set", EMAIL, "doc tor")).isEqualTo(2);
            assertThat(command.run("set", EMAIL, "ad$min")).isEqualTo(2);

            assertThat(err()).contains("doc tor").contains("ad$min");
            verify(auth, never()).setCustomUserClaims(anyString(), anyMap());
        }

        @Test
        @DisplayName("refuses an empty list")
        void refusesEmptyList() throws FirebaseAuthException {
            assertThat(command.run("set", EMAIL, "")).isEqualTo(2);
            assertThat(command.run("set", EMAIL, " , ")).isEqualTo(2);

            verify(auth, never()).setCustomUserClaims(anyString(), anyMap());
        }
    }

    @Nested
    @DisplayName("show")
    class Show {

        @Test
        @DisplayName("prints the roles claim")
        void printsRoles() {
            // Given
            when(user.getCustomClaims()).thenReturn(Map.of("roles", List.of("doctor", "admin")));

            // When
            int code = command.run("show", EMAIL);

            // Then
            assertThat(code).isZero();
            assertThat(out()).contains("roles of a@example.com (uid u1): doctor,admin");
        }

        @Test
        @DisplayName("prints (none) when the claim is missing")
        void printsNoneWithoutClaim() {
            int code = command.run("show", EMAIL);

            assertThat(code).isZero();
            assertThat(out()).contains("roles of a@example.com (uid u1): (none)");
        }
    }

    @Nested
    @DisplayName("revoke")
    class Revoke {

        @Test
        @DisplayName("revokes the refresh tokens of the user")
        void revokesRefreshTokens() throws FirebaseAuthException {
            // When
            int code = command.run("revoke", EMAIL);

            // Then
            assertThat(code).isZero();
            verify(auth).revokeRefreshTokens(UID);
            assertThat(out())
                    .contains("revoked refresh tokens of a@example.com (uid u1);"
                            + " the gateway refuses their tokens from now on");
        }
    }

    @Nested
    @DisplayName("Firebase errors")
    class Errors {

        @Test
        @DisplayName("an unknown user is exit 1 with a plain sentence")
        void unknownUserIsExitOne() throws FirebaseAuthException {
            // Given
            when(auth.getUserByEmail(EMAIL)).thenThrow(failure("no such user", AuthErrorCode.USER_NOT_FOUND));

            // When
            int code = command.run("show", EMAIL);

            // Then
            assertThat(code).isEqualTo(1);
            assertThat(err().strip()).isEqualTo("no user with email a@example.com");
        }

        @Test
        @DisplayName("any other error names the codes and never the message")
        void otherErrorNamesCodeNotMessage() throws FirebaseAuthException {
            // Given
            when(auth.getUserByEmail(EMAIL)).thenThrow(failure("secret-detail", AuthErrorCode.INVALID_ID_TOKEN));

            // When
            int code = command.run("show", EMAIL);

            // Then
            assertThat(code).isEqualTo(1);
            assertThat(err()).contains("firebase error: INTERNAL/INVALID_ID_TOKEN").doesNotContain("secret-detail");
        }

        private FirebaseAuthException failure(String detail, AuthErrorCode authCode) {
            return new FirebaseAuthException(ErrorCode.INTERNAL, detail, null, null, authCode);
        }
    }

    @Nested
    @DisplayName("usage")
    class Usage {

        @Test
        @DisplayName("no arguments is exit 2")
        void noArgs() {
            assertThat(command.run()).isEqualTo(2);
            assertThat(err()).contains("set <email> <role,role>").contains("show <email>").contains("revoke <email>");
        }

        @Test
        @DisplayName("an unknown command is exit 2")
        void unknownCommand() {
            assertThat(command.run("delete", EMAIL)).isEqualTo(2);
        }

        @Test
        @DisplayName("a missing email is exit 2")
        void missingEmail() {
            assertThat(command.run("show")).isEqualTo(2);
            assertThat(command.run("set", EMAIL)).isEqualTo(2);
        }

        @Test
        @DisplayName("a blank email is exit 2, before any Firebase call")
        void blankEmail() throws FirebaseAuthException {
            assertThat(command.run("show", "")).isEqualTo(2);
            assertThat(command.run("set", "  ", "doctor")).isEqualTo(2);
            assertThat(command.run("revoke", " ")).isEqualTo(2);

            assertThat(err()).contains("no email given");
            verify(auth, never()).getUserByEmail(anyString());
        }
    }
}
