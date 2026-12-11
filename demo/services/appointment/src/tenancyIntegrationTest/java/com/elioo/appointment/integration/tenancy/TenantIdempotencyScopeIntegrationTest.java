package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;

import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.TestTenancy;
import com.elioo.appointment.integration.idempotency.IdempotencyProbeRoute;
import com.elioo.appointment.integration.idempotency.IdempotencyProbeService;
import com.elioo.appointment.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An Idempotency-Key's scope is the caller's tenant and user (P51, T§5.3), whatever the isolation: with
 * {@code isolation=rls} the keys are the service's own table, which names no tenant, so the same user id in two tenants
 * (an {@code api-client}'s {@code ref:<id>} above all) must still be two scopes. Runs with both isolations: the probe's
 * table is in alpha's and beta's schemas ({@code schema}), or once in the service's schema ({@code rls}). The reactive
 * stack's test of the same name asks the same question and expects the same answer.
 */
@DisplayName("Idempotency-Key scope per tenant")
@Import({IdempotencyProbeRoute.class, IdempotencyProbeService.class})
class TenantIdempotencyScopeIntegrationTest extends AbstractIntegrationTest {

    private static final List<String> PROBE_TENANTS = List.of("alpha", "beta");
    private static final UUID GROUP = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final String BODY = "{\"label\":\"a\",\"note\":\"n\"}";
    private static final String KEY = "key-1";
    private static final JsonMapper JSON = new JsonMapper();

    /** One answer: its status and the created id. */
    record Answer(int status, String id) {
    }

    /** The probe tables this isolation needs: each tenant's own, as {@code tenant_owner}; or the service's one. */
    private static List<String> probeTables() {
        return TestTenancy.placesTenants()
                ? PROBE_TENANTS.stream().map(slug -> TenantNames.schema(slug) + ".idem_probe").toList()
                : List.of(SCHEMA + ".idem_probe");
    }

    @BeforeAll
    static void createProbeTables() throws SQLException {
        dropProbeTables();
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            if (TestTenancy.placesTenants()) {
                statement.execute("SET ROLE tenant_owner");
            }
            for (String table : probeTables()) {
                statement.execute("CREATE TABLE " + table + " (id uuid PRIMARY KEY, group_id uuid, label text)");
                statement.execute("GRANT ALL ON " + table + " TO PUBLIC");
            }
            statement.execute("RESET ROLE");
        }
    }

    @AfterAll
    static void dropProbeTables() throws SQLException {
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            for (String table : probeTables()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private Answer post(String tenant) {
        var result = webTestClient.post().uri(IdempotencyProbeRoute.PATH, GROUP)
                .header("Authorization", "Bearer " + TestJwts.tenantToken("user-a", tenant, "organization", "KIT-A"))
                .header(IdempotencyKey.HEADER, KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(BODY)
                .exchange()
                .expectBody(String.class)
                .returnResult();
        JsonNode body = JSON.readTree(result.getResponseBody());
        return new Answer(result.getStatus().value(), body.path("data").path("id").asString());
    }

    @Test
    @DisplayName("the same user id and Idempotency-Key in alpha and beta are two requests; each repeat replays its own tenant's")
    void sameUserAndKeyInTwoTenantsAreTwoRequests() {
        Answer alpha = post("alpha");
        Answer beta = post("beta");
        Answer alphaAgain = post("alpha");
        Answer betaAgain = post("beta");

        assertThat(List.of(alpha.status(), beta.status(), alphaAgain.status(), betaAgain.status()))
                .containsOnly(201);
        assertThat(beta.id()).isNotEmpty().isNotEqualTo(alpha.id());
        assertThat(alphaAgain.id()).isEqualTo(alpha.id());
        assertThat(betaAgain.id()).isEqualTo(beta.id());
    }
}
