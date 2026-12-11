package com.elioo.appointment.core.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The value of {@code --elioo.migrate} (P51): {@code deploy} or {@code watch}; nothing means a normal run. */
@DisplayName("MigrateMode")
class MigrateModeTest {

    @Test
    @DisplayName("deploy and watch are parsed, in any case, around any spaces")
    void parsesDeployAndWatch() {
        assertThat(MigrateMode.of("deploy")).contains(MigrateMode.DEPLOY);
        assertThat(MigrateMode.of(" Watch ")).contains(MigrateMode.WATCH);
    }

    @Test
    @DisplayName("a missing or blank value is no mode")
    void blankIsNone() {
        assertThat(MigrateMode.of(null)).isEmpty();
        assertThat(MigrateMode.of("")).isEmpty();
        assertThat(MigrateMode.of("  ")).isEmpty();
    }

    @Test
    @DisplayName("any other value is refused, and the message does not repeat it")
    void unknownRefused() {
        assertThatThrownBy(() -> MigrateMode.of("rollback"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("rollback");
    }
}
