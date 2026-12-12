package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** An event's {@code change} (spec §5.1): the three built-ins or a documented entity word. */
@DisplayName("ChangeType")
class ChangeTypeTest {

    @Test
    @DisplayName("CREATED, UPDATED and DELETED are constants; of() gives the same values")
    void builtInsAreConstants() {
        assertThat(ChangeType.CREATED.value()).isEqualTo("CREATED");
        assertThat(ChangeType.UPDATED.value()).isEqualTo("UPDATED");
        assertThat(ChangeType.DELETED.value()).isEqualTo("DELETED");
        assertThat(ChangeType.of("UPDATED")).isEqualTo(ChangeType.UPDATED);
    }

    @Test
    @DisplayName("an entity-specific word such as CANCELLED is accepted")
    void entityWordAccepted() {
        ChangeType cancelled = ChangeType.of("CANCELLED");

        assertThat(cancelled.value()).isEqualTo("CANCELLED");
        assertThat(cancelled.isDeleted()).isFalse();
    }

    @Test
    @DisplayName("lowercase, blank, too long or null is refused")
    void lowercaseRefused() {
        assertThatThrownBy(() -> ChangeType.of("cancelled")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChangeType.of(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChangeType.of("A" + "B".repeat(32))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChangeType.of(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("only DELETED is a deletion")
    void deletedIsDeleted() {
        assertThat(ChangeType.DELETED.isDeleted()).isTrue();
        assertThat(ChangeType.of("DELETED").isDeleted()).isTrue();
        assertThat(ChangeType.CREATED.isDeleted()).isFalse();
        assertThat(ChangeType.UPDATED.isDeleted()).isFalse();
    }
}
