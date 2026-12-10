package com.elioo.appointment.core.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code elioo.migrate.*} (P51): the migrator's password never reaches a log line through the record's text (D17, P32). */
@DisplayName("MigrateProperties")
class MigratePropertiesTest {

    @Test
    @DisplayName("toString never holds the password")
    void toStringHoldsNoPassword() {
        MigrateProperties properties = new MigrateProperties("deploy", "migrator_x", "pa55-word-4711", 4,
                Duration.ofMinutes(5), Duration.ofSeconds(60));

        assertThat(properties.toString()).doesNotContain("pa55-word-4711").contains("parallelism=4");
    }
}
