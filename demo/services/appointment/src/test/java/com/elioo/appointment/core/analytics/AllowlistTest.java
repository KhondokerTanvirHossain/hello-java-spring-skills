package com.elioo.appointment.core.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The allowlist file's form (P52): a bad key or name is refused, naming it. */
@DisplayName("Allowlist")
class AllowlistTest {

    @Test
    @DisplayName("a table loads with its columns, hash list and reasons")
    void loadsATable() {
        Allowlist allowlist = load("""
                version: 3
                tables:
                  appointment:
                    columns: [id, patient_id, created_by]
                    hash: [patient_id]
                    reason-identifying:
                      created_by: shown in the audit report
                """);

        assertThat(allowlist.version()).isEqualTo(3);
        Allowlist.Table table = allowlist.tables().get("appointment");
        assertThat(table.columns()).containsExactly("id", "patient_id", "created_by");
        assertThat(table.hash()).containsExactly("patient_id");
        assertThat(table.reasonIdentifying()).containsEntry("created_by", "shown in the audit report");
    }

    @Test
    @DisplayName("an unknown key, a version below 1, empty columns and a bad name are each refused by name")
    void refusesBadFiles() {
        assertThatThrownBy(() -> load("version: 1\ntabels: {}\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tabels");
        assertThatThrownBy(() -> load("version: 1\ntables:\n  a:\n    columns: [id]\n    hashh: [id]\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("hashh");
        assertThatThrownBy(() -> load("version: 0\ntables: {}\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("version");
        assertThatThrownBy(() -> load("version: 1\ntables:\n  appointment:\n    columns: []\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("appointment.columns");
        assertThatThrownBy(() -> load("version: 1\ntables:\n  Appointment:\n    columns: [id]\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Appointment");
        assertThatThrownBy(() -> load("version: 1\ntables:\n  appointment:\n    columns: [id, \"x; drop\"]\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("x; drop");
        assertThatThrownBy(() -> load("version: 1\ntables:\n  a:\n    columns: [" + "c".repeat(64) + "]\n"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Allowlist load(String yaml) {
        return Allowlist.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }
}
