package com.elioo.tenants.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CommandResult")
class CommandResultTest {

    private static final String ID = "0197a4c2-7d3e-7a1b-8c2d-3e4f5a6b7c8d";
    private static final String SHA = "a".repeat(64);

    private static String json(String status, String location, String sha, String bytes, String error, String service) {
        return "{\"commandId\":\"" + ID + "\",\"tenantId\":\"acme\",\"kind\":\"export\",\"service\":\"" + service
                + "\",\"context\":\"clinic\",\"status\":\"" + status + "\",\"location\":" + quoted(location)
                + ",\"sha256\":" + quoted(sha) + ",\"bytes\":" + bytes + ",\"error\":" + quoted(error)
                + ",\"at\":\"2026-12-09T10:00:00Z\"}";
    }

    private static String quoted(String text) {
        return text == null ? "null" : "\"" + text + "\"";
    }

    @Test
    @DisplayName("a succeeded export is read with its location, checksum and size")
    void succeeded() {
        CommandResult result = CommandResult.parse(json("succeeded", "file:/exports/acme/x.zip", SHA, "1234", null, "appointment"));

        assertThat(result).isEqualTo(new CommandResult(UUID.fromString(ID), "acme", "export", "appointment", "clinic",
                "succeeded", "file:/exports/acme/x.zip", SHA, 1234L, null, Instant.parse("2026-12-09T10:00:00Z")));
        assertThat(result.succeeded()).isTrue();
    }

    @Test
    @DisplayName("a failed result carries its error")
    void failed() {
        CommandResult result = CommandResult.parse(json("failed", null, null, "null", "SQLException", "appointment"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.error()).isEqualTo("SQLException");
    }

    @Test
    @DisplayName("a result that breaks the contract is refused, naming places and never values")
    void invalid() {
        assertThatThrownBy(() -> CommandResult.parse(json("failed", null, null, "null", null, "appointment")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CommandResult.parse(json("succeeded", null, null, "null", null, "appointment")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CommandResult.parse(json("succeeded", "x", "not-hex", "1", null, "appointment")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("not-hex");
        assertThatThrownBy(() -> CommandResult.parse(json("done", null, null, "null", null, "appointment")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CommandResult.parse(json("failed", null, null, "null", "E", "Not A Service")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CommandResult.parse("not json")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CommandResult.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
