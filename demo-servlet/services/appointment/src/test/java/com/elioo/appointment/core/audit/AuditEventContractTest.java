package com.elioo.appointment.core.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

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

    @Test
    @DisplayName("a tenant id is written and read back; the example, which has none, says null (P50: optional)")
    void tenantIdRoundTrips() throws IOException {
        AuditEvent untenanted = example();
        AuditEvent tenanted = new AuditEvent(untenanted.auditId(), untenanted.service(), untenanted.serviceVersion(),
                untenanted.entityType(), untenanted.entityId(), untenanted.subjectId(), untenanted.action(),
                untenanted.actor(), untenanted.actorType(), untenanted.actorRoles(), untenanted.occurredAt(),
                untenanted.traceId(), untenanted.clientRequestId(), untenanted.changes(), untenanted.purpose(),
                "alpha");

        JsonNode written = MAPPER.valueToTree(tenanted);

        assertThat(untenanted.tenantId()).isNull();
        assertThat(written.path("tenantId").asString()).isEqualTo("alpha");
        assertThat(MAPPER.treeToValue(written, AuditEvent.class)).isEqualTo(tenanted);
    }

    @Test
    @DisplayName("the key starts with the tenant when there is one, and is as it was when there is none")
    void keyStartsWithTenant() throws IOException {
        AuditEvent untenanted = example();
        AuditEvent tenanted = new AuditEvent(untenanted.auditId(), untenanted.service(), untenanted.serviceVersion(),
                untenanted.entityType(), untenanted.entityId(), untenanted.subjectId(), untenanted.action(),
                untenanted.actor(), untenanted.actorType(), untenanted.actorRoles(), untenanted.occurredAt(),
                untenanted.traceId(), untenanted.clientRequestId(), untenanted.changes(), untenanted.purpose(),
                "north-clinic");
        UUID entity = untenanted.entityId();

        assertThat(untenanted.key()).isEqualTo("prescription:" + entity);
        assertThat(tenanted.key()).isEqualTo("north-clinic:prescription:" + entity);
    }

    private static AuditEvent example() throws IOException {
        try (InputStream in = AuditEventContractTest.class.getResourceAsStream("/audit/audit-event-v1.json")) {
            return MAPPER.treeToValue(MAPPER.readTree(in), AuditEvent.class);
        }
    }
}
