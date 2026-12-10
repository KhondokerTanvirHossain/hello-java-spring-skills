package com.elioo.tenants.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TemporaryPassword")
class TemporaryPasswordTest {

    @Test
    @DisplayName("24 characters with a lower case letter, an upper case letter, a digit and a symbol, never the same twice")
    void shape() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String password = TemporaryPassword.generate();
            assertThat(password).hasSize(24).matches(".*[a-z].*").matches(".*[A-Z].*").matches(".*[0-9].*").matches(".*[!@#%*+=?-].*");
            seen.add(password);
        }
        assertThat(seen).hasSize(200);
    }
}
