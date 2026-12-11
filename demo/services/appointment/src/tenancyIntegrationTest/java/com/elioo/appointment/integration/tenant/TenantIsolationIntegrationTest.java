package com.elioo.appointment.integration.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import com.elioo.appointment.core.tenancy.MigrationResult;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;
import com.elioo.appointment.integration.security.TestJwts;
import com.elioo.appointment.integration.tenancy.AbstractTenancyIntegrationTest;
import com.elioo.appointment.integration.tenancy.TenancySql;

/**
 * The appointment service on the tenant data path (P51, GUIDE §18): each tenant's rows live in its own schema, and a
 * caller reads its own tenant's only. The demo's tenants are made here as the registry and the migrator make them:
 * {@code acme} (organization mode) and {@code partner} (api-client, client {@code api-partner}) are provisioned on
 * {@code shared-1}, their schemas migrated with the service's tenant changelog, and their {@code platform.tenant.v1}
 * records handed to the running service's tenant directory; {@code beta} and {@code alpha} are the kit's test tenants.
 * Every request is a real one, with a signed token naming its tenant.
 */
@DisplayName("Tenant isolation in the appointment service")
class TenantIsolationIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String DOCTOR_ME = "/api/v1/appointment/doctor/me";
    private static final String DIRECTORY = "/api/v1/appointment/patient/doctors";
    private static final String SUBJECT_REF = "X-Subject-Ref";
    /** The tenants this test makes, beside the kit's: their schemas are emptied before each test. */
    private static final List<String> DEMO_TENANTS = List.of("acme", "partner");

    @Autowired
    private TenantDirectory directory;

    /** Provisions and migrates the demo's tenants once: both steps are idempotent. */
    @BeforeAll
    static void provisionDemoTenants() throws SQLException {
        String database = TenancySql.databaseOf(TenancySql.SHARED_ALIAS);
        TenancySql.provision(database, DEMO_TENANTS.toArray(String[]::new));
        TenantSchemaMigrator migrator = new TenantSchemaMigrator(
                TenancySql.tenancy(Map.of(TenancySql.SHARED_ALIAS, database)), TenancySql.migrate(2),
                TenancySql.SERVICE, Clock.systemUTC());
        for (String slug : DEMO_TENANTS) {
            MigrationResult result = migrator.migrateTenant(TenancySql.tenant(slug, TenancySql.SHARED_ALIAS));
            assertThat(result.status()).as(slug + " migrated").isEqualTo(MigrationResult.Status.SUCCEEDED);
        }
    }

    /** The demo's tenants' records, as the registry publishes them; then their schemas emptied. */
    @BeforeEach
    void demoTenants() throws SQLException {
        directory.apply("acme", record("acme", "Acme Clinic", "[\"organization\"]", "[]"));
        directory.apply("partner", record("partner", "Partner Systems", "[\"api-client\"]", "[\"api-partner\"]"));
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(TenancySql.SHARED_ALIAS));
                Statement statement = superuser.createStatement()) {
            for (String slug : DEMO_TENANTS) {
                List<String> tables = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery("SELECT table_name FROM information_schema.tables"
                        + " WHERE table_schema = '" + TenantNames.schema(slug) + "' AND table_type = 'BASE TABLE'"
                        + " AND table_name NOT LIKE 'databasechangelog%'")) {
                    while (rows.next()) {
                        tables.add(TenantNames.schema(slug) + "." + rows.getString(1));
                    }
                }
                if (!tables.isEmpty()) {
                    statement.execute("TRUNCATE " + String.join(", ", tables) + " CASCADE");
                }
            }
        }
    }

    private static String record(String slug, String name, String modes, String clientIds) {
        return """
                {"id": "%s", "name": "%s", "status": "active", "modes": %s,
                 "identity": {"realm": null, "organizationId": null, "clientIds": %s}, "hosts": [],
                 "placements": {"%s": {"database": "%s", "schema": "%s"}},
                 "plan": "standard", "limits": {"requestsPerSecond": 50},
                 "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(slug, name, modes, clientIds, TenancySql.CONTEXT, TenancySql.SHARED_ALIAS,
                TenantNames.schema(slug));
    }

    /** A token of the tenant's organization: the shared realm, the tenant in {@code tenant_id}. */
    private static String member(String subject, String tenant, String role) {
        return TestJwts.tenantToken(subject, tenant, "organization", role);
    }

    private void registerDoctor(String token, String subjectRef, String fullName) {
        webTestClient.post().uri(DOCTOR_ME)
                .headers(headers -> {
                    headers.setBearerAuth(token);
                    if (subjectRef != null) {
                        headers.set(SUBJECT_REF, subjectRef);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "fullName": "%s", "specialty": "Cardiology" }
                        """.formatted(fullName))
                .exchange()
                .expectStatus().isCreated();
    }

    private static long count(String sql) throws SQLException {
        try (Connection superuser = TenancySql.superuser(TenancySql.databaseOf(TenancySql.SHARED_ALIAS));
                Statement statement = superuser.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @Test
    @DisplayName("the doctor directory lists the caller's tenant's doctors only")
    void doctorsListedOnlyForTheCallersTenant() {
        registerDoctor(member("dr-acme", "acme", "DOCTOR"), null, "Dr. Acme");
        registerDoctor(member("dr-beta", "beta", "DOCTOR"), null, "Dr. Beta");

        webTestClient.get().uri(DIRECTORY)
                .headers(headers -> headers.setBearerAuth(member("pt-acme", "acme", "PATIENT")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(1)
                .jsonPath("$.data[0].fullName").isEqualTo("Dr. Acme")
                .jsonPath("$.meta.pagination.totalElements").isEqualTo(1);
    }

    @Test
    @DisplayName("a tenant's row lands in its own schema: t_acme.doctor and t_beta.doctor hold one each")
    void rowLandsInTenantSchema() throws SQLException {
        registerDoctor(member("dr-acme", "acme", "DOCTOR"), null, "Dr. Acme");
        registerDoctor(member("dr-beta", "beta", "DOCTOR"), null, "Dr. Beta");

        assertThat(count("SELECT count(*) FROM t_acme.doctor")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM t_beta.doctor")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM t_acme.doctor WHERE user_id = 'dr-acme'")).isEqualTo(1);
    }

    @Test
    @DisplayName("an API client's X-Subject-Ref doctor belongs to its tenant: the same reference elsewhere finds none")
    void subjectRefDoctorIsTenantScoped() throws SQLException {
        registerDoctor(TestJwts.forApiClient("api-partner", "partner", "DOCTOR"), "dr-001", "Dr. Partner");

        assertThat(count("SELECT count(*) FROM t_partner.doctor WHERE user_id = 'ref:dr-001'")).isEqualTo(1);
        webTestClient.get().uri(DOCTOR_ME)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("api-partner", "partner", "DOCTOR"));
                    headers.set(SUBJECT_REF, "dr-001");
                })
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.data.fullName").isEqualTo("Dr. Partner");
        webTestClient.get().uri(DOCTOR_ME)
                .headers(headers -> {
                    headers.setBearerAuth(TestJwts.forApiClient("alpha-integration", "alpha", "DOCTOR"));
                    headers.set(SUBJECT_REF, "dr-001");
                })
                .exchange()
                .expectStatus().isNotFound();
    }
}
