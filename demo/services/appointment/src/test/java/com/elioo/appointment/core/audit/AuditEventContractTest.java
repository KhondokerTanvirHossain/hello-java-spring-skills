package com.elioo.appointment.core.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The audit event's JSON is a contract with the audit service (spec §5.1): a checked-in example pins it. */
@DisplayName("AuditEvent contract")
class AuditEventContractTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    @DisplayName("the event serialises to the checked-in example and the example parses back to the event")
    void jsonMatchesCheckedInExample() throws IOException {
        JsonNode example;
        try (InputStream in = getClass().getResourceAsStream("/audit/audit-event-v1.json")) {
            example = MAPPER.readTree(in);
        }

        AuditEvent parsed = MAPPER.treeToValue(example, AuditEvent.class);

        JsonNode written = MAPPER.valueToTree(parsed);
        assertThat(written).isEqualTo(example);
        assertThat(MAPPER.treeToValue(written, AuditEvent.class)).isEqualTo(parsed);
        assertThat(parsed.action()).isEqualTo("UPDATED");
        assertThat(parsed.changes()).containsOnlyKeys("dosage");
    }
}
