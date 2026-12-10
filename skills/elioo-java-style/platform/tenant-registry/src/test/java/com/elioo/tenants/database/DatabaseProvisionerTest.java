package com.elioo.tenants.database;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("DatabaseProvisioner")
class DatabaseProvisionerTest {

    @Test
    @DisplayName("a service name over 59 characters is refused before any SQL: app_<service> would pass 63 bytes")
    void serviceNameOver59CharactersRefused() {
        assertThatCode(() -> DatabaseProvisioner.requireService("a".repeat(59))).doesNotThrowAnyException();
        assertThatThrownBy(() -> DatabaseProvisioner.requireService("a".repeat(60))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DatabaseProvisioner.requireService(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DatabaseProvisioner.requireService("Appointment")).isInstanceOf(IllegalArgumentException.class);
    }
}
