package com.elioo.platform.firebase.roles;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("RolesTool")
class RolesToolTest {

    @Nested
    @DisplayName("launch()")
    class Launch {

        @Test
        @DisplayName("exits 2 and names the variable when the credentials are not set")
        void missingCredentialsIsExitTwo() {
            // Given
            ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
            PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
            PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

            // When
            int code = RolesTool.launch(Map.of(), new String[] {"show", "a@example.com"}, out, err);

            // Then
            assertThat(code).isEqualTo(2);
            assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains("GOOGLE_APPLICATION_CREDENTIALS");
        }

        @Test
        @DisplayName("exits 2 when the credentials variable is blank")
        void blankCredentialsIsExitTwo() {
            // Given
            ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
            PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
            PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

            // When
            int code = RolesTool.launch(
                    Map.of("GOOGLE_APPLICATION_CREDENTIALS", "  "), new String[] {"show", "a@example.com"}, out, err);

            // Then
            assertThat(code).isEqualTo(2);
            assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains("GOOGLE_APPLICATION_CREDENTIALS");
        }
    }
}
