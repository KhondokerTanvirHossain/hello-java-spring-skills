package com.elioo.tenants.tenant;

import static com.elioo.tenants.tenant.TenantFixtures.CLOCK;
import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static com.elioo.tenants.tenant.TenantFixtures.tenant;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.messaging.CommandResult;
import com.elioo.tenants.support.RegistryDatabase;

import tools.jackson.databind.json.JsonMapper;

/** Which answer to a command is kept when a service answers twice, and only for its command's tenant and kind (R4), against the registry's Postgres. */
@DisplayName("CommandResultStore")
class CommandResultStoreIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-09T10:00:00Z");
    private static final String SHA = "b".repeat(64);

    private static CommandResultStore results;
    private static TenantStore tenants;

    @BeforeAll
    static void connect() {
        DataSource dataSource = new DriverManagerDataSource(RegistryDatabase.POSTGRES.getJdbcUrl(), RegistryDatabase.RUNTIME,
                RegistryDatabase.RUNTIME_PASSWORD);
        JdbcClient jdbc = JdbcClient.create(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tenants = new TenantStore(jdbc, tx, JsonMapper.builder().build(), CLOCK);
        results = new CommandResultStore(jdbc);
    }

    private static CommandResult succeeded(UUID command, String tenant, Instant at) {
        return new CommandResult(command, tenant, "export", "audit", "audit", "succeeded", "file:/x/audit-audit.zip", SHA, 10L, null, at);
    }

    private static CommandResult failed(UUID command, String tenant, Instant at) {
        return new CommandResult(command, tenant, "export", "audit", "audit", "failed", null, null, null, "exists", at);
    }

    private String newTenant() {
        String id = slug();
        tenants.insert(tenant(id));
        return id;
    }

    /** An export command the registry sent about the tenant. */
    private static UUID sentExport(String tenantId) {
        UUID sent = UUID.randomUUID();
        results.recordCommand(sent, tenantId, "export", T0.minusSeconds(60));
        return sent;
    }

    @Test
    @DisplayName("a failed answer that comes after a succeeded one never replaces it")
    void succeededIsNeverReplaced() {
        String id = newTenant();
        UUID command = sentExport(id);

        results.upsert(succeeded(command, id, T0));
        results.upsert(failed(command, id, T0.plusSeconds(5)));

        assertThat(results.ofCommand(command)).singleElement()
                .satisfies(row -> assertThat(row.status()).isEqualTo("succeeded"))
                .satisfies(row -> assertThat(row.location()).isEqualTo("file:/x/audit-audit.zip"));
    }

    @Test
    @DisplayName("a second succeeded answer changes nothing")
    void repeatedSuccessIsHarmless() {
        String id = newTenant();
        UUID command = sentExport(id);

        results.upsert(succeeded(command, id, T0));
        results.upsert(succeeded(command, id, T0.plusSeconds(5)));

        assertThat(results.ofCommand(command)).singleElement().satisfies(row -> assertThat(row.reportedAt()).isEqualTo(T0));
    }

    @Test
    @DisplayName("otherwise the newest answer wins: a later success replaces a failure, an older failure does not")
    void newestWins() {
        String id = newTenant();
        UUID command = sentExport(id);

        results.upsert(failed(command, id, T0));
        results.upsert(failed(command, id, T0.plusSeconds(1)));
        assertThat(results.ofCommand(command)).singleElement().satisfies(row -> assertThat(row.reportedAt()).isEqualTo(T0.plusSeconds(1)));
        results.upsert(failed(command, id, T0.minusSeconds(9)));
        assertThat(results.ofCommand(command)).singleElement().satisfies(row -> assertThat(row.reportedAt()).isEqualTo(T0.plusSeconds(1)));
        results.upsert(succeeded(command, id, T0.plusSeconds(2)));

        assertThat(results.ofCommand(command)).singleElement().satisfies(row -> assertThat(row.status()).isEqualTo("succeeded"));
    }

    @Test
    @DisplayName("the answers of other commands are kept apart")
    void commandsAreKeptApart() {
        String id = newTenant();
        UUID first = sentExport(id);
        UUID second = sentExport(id);

        results.upsert(succeeded(first, id, T0));
        results.upsert(failed(second, id, T0));

        assertThat(results.ofCommand(first)).singleElement().satisfies(row -> assertThat(row.status()).isEqualTo("succeeded"));
        assertThat(results.ofCommand(second)).singleElement().satisfies(row -> assertThat(row.status()).isEqualTo("failed"));
        assertThat(results.of(id)).hasSize(2);
    }

    @Test
    @DisplayName("an answer is kept only for its command's tenant and kind, and an answer to an unknown command not at all")
    void answersAreBoundToTheirCommand() {
        String id = newTenant();
        String other = newTenant();
        UUID command = sentExport(id);

        assertThat(results.upsert(succeeded(command, other, T0))).isFalse();
        assertThat(results.upsert(new CommandResult(command, id, "remove-audit", "audit", "audit", "succeeded", null, null, null,
                null, T0))).isFalse();
        assertThat(results.upsert(succeeded(UUID.randomUUID(), id, T0))).isFalse();

        assertThat(results.ofCommand(command)).isEmpty();
        assertThat(results.of(id)).isEmpty();
        assertThat(results.of(other)).isEmpty();
        assertThat(results.command(command)).contains(new CommandResultStore.SentCommand(id, "export"));

        assertThat(results.upsert(succeeded(command, id, T0))).isTrue();
        assertThat(results.ofCommand(command)).singleElement().satisfies(row -> assertThat(row.kind()).isEqualTo("export"));
    }
}
