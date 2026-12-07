package com.elioo.appointment.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** An audit action is one upper-case word (spec §5.1). */
@DisplayName("AuditAction")
class AuditActionTest {

    @Test
    @DisplayName("the standard actions are named by their word")
    void standardActions() {
        assertThat(AuditAction.CREATED.name()).isEqualTo("CREATED");
        assertThat(AuditAction.UPDATED.name()).isEqualTo("UPDATED");
        assertThat(AuditAction.DELETED.name()).isEqualTo("DELETED");
        assertThat(AuditAction.VIEWED.name()).isEqualTo("VIEWED");
    }

    @Test
    @DisplayName("a domain word is accepted")
    void domainWordAccepted() {
        assertThat(AuditAction.of("RESCHEDULED").name()).isEqualTo("RESCHEDULED");
        assertThat(AuditAction.of("PIN_RESET").name()).isEqualTo("PIN_RESET");
    }

    @Test
    @DisplayName("lower case, empty, null and a 41-character word are refused")
    void badWordsRefused() {
        assertThatThrownBy(() -> AuditAction.of("rescheduled")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditAction.of("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditAction.of(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditAction.of("A".repeat(41))).isInstanceOf(IllegalArgumentException.class);
        assertThat(AuditAction.of("A".repeat(40)).name()).hasSize(40);
    }
}
