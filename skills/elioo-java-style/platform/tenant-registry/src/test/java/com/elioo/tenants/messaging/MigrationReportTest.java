package com.elioo.tenants.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MigrationReport")
class MigrationReportTest {

    private static String json(String status, String error, String at) {
        return "{\"tenantId\":\"acme\",\"service\":\"appointment\",\"context\":\"clinic\",\"status\":\"" + status
                + "\",\"error\":" + (error == null ? "null" : "\"" + error + "\"") + ",\"at\":\"" + at + "\"}";
    }

    @Test
    @DisplayName("a succeeded report is read with its time")
    void succeeded() {
        MigrationReport report = MigrationReport.parse(json("succeeded", null, "2026-12-09T10:00:00Z"));

        assertThat(report).isEqualTo(new MigrationReport("acme", "appointment", "clinic", "succeeded", null,
                Instant.parse("2026-12-09T10:00:00Z")));
        assertThat(report.failed()).isFalse();
    }

    @Test
    @DisplayName("a failed report carries its error, and a time with an offset is read")
    void failed() {
        MigrationReport report = MigrationReport.parse(json("failed", "SQLException", "2026-12-09T11:00:00+01:00"));

        assertThat(report.failed()).isTrue();
        assertThat(report.error()).isEqualTo("SQLException");
        assertThat(report.at()).isEqualTo(Instant.parse("2026-12-09T10:00:00Z"));
    }

    @Test
    @DisplayName("a failed report without an error, an unknown status and text that is no JSON are refused")
    void invalid() {
        assertThatThrownBy(() -> MigrationReport.parse(json("failed", null, "2026-12-09T10:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MigrationReport.parse(json("done", null, "2026-12-09T10:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MigrationReport.parse("not json")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MigrationReport.parse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MigrationReport.parse(json("succeeded", null, "yesterday")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a service the registry's table cannot hold is refused, and the message holds no value")
    void serviceName() {
        String value = json("succeeded", null, "2026-12-09T10:00:00Z").replace("appointment", "Bad_Service");

        assertThatThrownBy(() -> MigrationReport.parse(value)).isInstanceOf(IllegalArgumentException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Bad_Service"));
    }
}
