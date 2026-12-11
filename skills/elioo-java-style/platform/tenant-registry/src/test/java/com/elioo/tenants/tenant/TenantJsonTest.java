package com.elioo.tenants.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@DisplayName("TenantJson")
class TenantJsonTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Instant AT = Instant.parse("2026-12-08T10:15:30.123456Z");

    private static Schema schema() throws Exception {
        try (InputStream in = TenantJsonTest.class.getResourceAsStream("/tenancy/platform.tenant.v1.schema.json")) {
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static Tenant tenant(TenantStatus status, boolean identity, AuditRetention retention) {
        return tenant("Acme Clinics", status, identity, retention);
    }

    private static Tenant tenant(String name, TenantStatus status, boolean identity, AuditRetention retention) {
        Map<String, Placement> placements = new LinkedHashMap<>();
        placements.put("clinic", new Placement("main", "t_acme"));
        placements.put("billing", new Placement("ledger", "t_acme"));
        return new Tenant("acme", name, EnumSet.of(TenantMode.REALM, TenantMode.API_CLIENT),
                identity ? new Identity("t-acme", null, List.of("api-acme")) : new Identity(null, null, List.of()),
                List.of("acme.example.org", "portal.acme.example.org"), placements, status, null, "standard",
                new OffboardingPolicy(true, 90, 0, retention), new Limits(50),
                new Tenant.FirstAdmin("admin", "admin@acme.example.org"), new Tenant.ApiClient("client-secret", null),
                AT, AT, null, null, null, 3);
    }

    @Test
    @DisplayName("the event is valid against platform.tenant.v1 for a provisioning, an active and a removed tenant")
    void eventMatchesTheContractSchema() throws Exception {
        Schema schema = schema();
        List<Tenant> tenants = List.of(
                tenant(TenantStatus.PROVISIONING, false, AuditRetention.parse("with-data")),
                tenant(TenantStatus.ACTIVE, true, AuditRetention.parse("with-data")),
                tenant(TenantStatus.REMOVED, true, AuditRetention.parse("P2Y")));
        for (Tenant tenant : tenants) {
            String json = TenantJson.event(tenant, MAPPER);
            assertThat(schema.validate(json, InputFormat.JSON)).as(tenant.status() + ": " + json).isEmpty();
        }
    }

    @Test
    @DisplayName("an invalid record is not valid: the schema check has teeth")
    void schemaRefusesAnExtraField() throws Exception {
        String json = TenantJson.event(tenant(TenantStatus.ACTIVE, true, AuditRetention.parse("with-data")), MAPPER);
        String extra = json.substring(0, json.length() - 1) + ",\"firstAdmin\":{}}";
        assertThat(schema().validate(extra, InputFormat.JSON)).isNotEmpty();
    }

    @Test
    @DisplayName("the schema refuses an event without name: the check would catch the field going missing")
    void schemaRefusesAnEventWithoutName() throws Exception {
        JsonNode event = MAPPER.readTree(TenantJson.event(tenant(TenantStatus.ACTIVE, true, AuditRetention.parse("with-data")), MAPPER));
        ((ObjectNode) event).remove("name");
        assertThat(schema().validate(event.toString(), InputFormat.JSON)).isNotEmpty();
    }

    @Test
    @DisplayName("a name with a quote and a non-ASCII letter round-trips and still validates")
    void nameNeedingEscapesRoundTrips() throws Exception {
        String name = "Cl\u00ednica \"Acme\" \\ Ltd";
        String json = TenantJson.event(tenant(name, TenantStatus.ACTIVE, true, AuditRetention.parse("with-data")), MAPPER);
        assertThat(MAPPER.readTree(json).get("name").asString()).isEqualTo(name);
        assertThat(schema().validate(json, InputFormat.JSON)).isEmpty();
    }

    @Test
    @DisplayName("the event has exactly the contract's fields in the contract's order, and nothing secret")
    void eventHasExactlyTheContractFields() {
        JsonNode event = MAPPER.readTree(TenantJson.event(tenant(TenantStatus.ACTIVE, true, AuditRetention.parse("P2Y")), MAPPER));
        List<String> keys = new ArrayList<>();
        event.propertyNames().forEach(keys::add);
        assertThat(keys).containsExactly("id", "name", "modes", "identity", "hosts", "placements", "status", "plan",
                "offboarding", "limits", "updatedAt");
        assertThat(event.get("id").asString()).isEqualTo("acme");
        assertThat(event.get("name").asString()).isEqualTo("Acme Clinics");
        assertThat(event.get("status").asString()).isEqualTo("active");
        assertThat(event.get("modes").toString()).isEqualTo("[\"realm\",\"api-client\"]");
        assertThat(names(event.get("identity"))).containsExactly("realm", "organizationId", "clientIds");
        assertThat(event.get("identity").get("organizationId").isNull()).isTrue();
        assertThat(names(event.get("offboarding"))).containsExactly("exportRequired", "graceDays", "dataRetentionDays", "auditRetention");
        assertThat(event.get("offboarding").get("auditRetention").asString()).isEqualTo("P2Y");
        assertThat(names(event.get("limits"))).containsExactly("requestsPerSecond");
        assertThat(names(event.get("placements").get("clinic"))).containsExactly("database", "schema");
        assertThat(event.get("placements").get("billing").get("schema").asString()).isEqualTo("t_acme");
        assertThat(event.get("updatedAt").asString()).isEqualTo("2026-12-08T10:15:30.123456Z");
        assertThat(event.toString()).doesNotContain("admin@acme").doesNotContain("client-secret");

        JsonNode withData = MAPPER.readTree(TenantJson.event(tenant(TenantStatus.ACTIVE, true, AuditRetention.parse("with-data")), MAPPER));
        assertThat(withData.get("offboarding").get("auditRetention").asString()).isEqualTo("with-data");
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().forEach(names::add);
        return names;
    }
}
