package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;

import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.idempotency.IdempotencyStore;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.integration.idempotency.IdempotencyProbeRoute;
import com.elioo.appointment.integration.idempotency.IdempotencyProbeService;
import com.elioo.appointment.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency-Keys under tenancy (P51, R9, R10): a key belongs to its tenant, so the same caller and key in two tenants
 * are two requests, and a retry replays only its own tenant's answer; the key's row takes its tenant from the tenant
 * transaction; the purge of expired keys runs on every database the service holds. The requests go through the kit's
 * idempotency probe ({@link IdempotencyProbeRoute}), whose table this test makes in alpha's and beta's schemas. The
 * reactive stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Idempotency-Keys per tenant")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
@Import({IdempotencyProbeRoute.class, IdempotencyProbeService.class})
class TenantIdempotencyIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final List<String> PROBE_TENANTS = List.of("alpha", "beta");
    private static final UUID GROUP = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final String BODY = "{\"label\":\"a\",\"note\":\"n\"}";
    private static final String KEY = "key-1";
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private IdempotencyStore store;

    /** One answer: its status and the created id. */
    record Answer(int status, String id) {
    }

    /** The probe's table in each tenant's schema, made as {@code tenant_owner}, as the migrator makes a tenant's tables. */
    @BeforeAll
    static void createProbeTables() throws SQLException {
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            for (String slug : PROBE_TENANTS) {
                statement.execute("DROP TABLE IF EXISTS " + TenantNames.schema(slug) + ".idem_probe");
            }
            statement.execute("SET ROLE tenant_owner");
            for (String slug : PROBE_TENANTS) {
                statement.execute("CREATE TABLE " + TenantNames.schema(slug)
                        + ".idem_probe (id uuid PRIMARY KEY, group_id uuid, label text)");
            }
            statement.execute("RESET ROLE");
        }
    }

    @AfterAll
    static void dropProbeTables() throws SQLException {
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            for (String slug : PROBE_TENANTS) {
                statement.execute("DROP TABLE IF EXISTS " + TenantNames.schema(slug) + ".idem_probe");
            }
        }
    }

    /** {@code own-1}'s platform rows: the base's cleanup reaches {@code shared-1} only. */
    @BeforeEach
    @AfterEach
    void emptyOwnDatabaseKeys() throws SQLException {
        try (Connection superuser = TenancySql.superuser(TenancySql.OWN_DATABASE);
                Statement statement = superuser.createStatement()) {
            statement.execute("TRUNCATE platform.idempotency_key");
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

    /** One column of {@code platform.idempotency_key} in a database ({@code null}: {@code shared-1}), as the superuser. */
    private static List<String> keyColumn(String database, String column) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement();
                ResultSet rows = statement.executeQuery("SELECT " + column + " FROM platform.idempotency_key ORDER BY "
                        + column)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    /** Keys of a tenant in a database, as the superuser: {@code expired} a day and a half old, {@code fresh} new. */
    private static void insertKeys(String database, String tenant, int expired, int fresh) throws SQLException {
        try (Connection superuser = TenancySql.superuser(database); Statement statement = superuser.createStatement()) {
            statement.execute("INSERT INTO platform.idempotency_key (tenant_id, scope, idem_key, fingerprint, created_at)"
                    + " SELECT '" + tenant + "', 'user-a', 'old-' || g, 'f', now() - interval '36 hours'"
                    + " FROM generate_series(1, " + expired + ") g");
            statement.execute("INSERT INTO platform.idempotency_key (tenant_id, scope, idem_key, fingerprint)"
                    + " SELECT '" + tenant + "', 'user-a', 'fresh-' || g, 'f' FROM generate_series(1, " + fresh + ") g");
        }
    }

    @Test
    @DisplayName("the same caller and Idempotency-Key in alpha, then beta, both create; a repeat in alpha replays alpha's")
    void idempotencyKeyDoesNotReplayAcrossTenants() throws SQLException {
        Answer alpha = post("alpha");
        Answer beta = post("beta");
        Answer alphaAgain = post("alpha");

        assertThat(alpha.status()).isEqualTo(201);
        assertThat(beta.status()).isEqualTo(201);
        assertThat(beta.id()).isNotEmpty().isNotEqualTo(alpha.id());
        assertThat(alphaAgain.status()).isEqualTo(201);
        assertThat(alphaAgain.id()).isEqualTo(alpha.id());
        assertThat(keyColumn(null, "tenant_id")).containsExactly("alpha", "beta");
    }

    @Test
    @DisplayName("the key's platform row carries the tenant of the transaction that claimed it")
    void platformIdempotencyRowCarriesTenant() throws SQLException {
        assertThat(post("alpha").status()).isEqualTo(201);

        assertThat(keyColumn(null, "tenant_id")).containsExactly("alpha");
        assertThat(keyColumn(null, "idem_key")).containsExactly(KEY);
    }

    @Test
    @DisplayName("the purge deletes the expired keys of every database, shared-1 and own-1, and keeps the fresh ones")
    void purgeRunsOnEveryDatabase() throws SQLException {
        insertKeys(null, "alpha", 2, 1);
        insertKeys(TenancySql.OWN_DATABASE, "delta", 3, 1);

        Integer purged = store.purgeExpired().block();

        assertThat(purged).isEqualTo(5);
        assertThat(keyColumn(null, "idem_key")).containsExactly("fresh-1");
        assertThat(keyColumn(TenancySql.OWN_DATABASE, "idem_key")).containsExactly("fresh-1");
    }
}
