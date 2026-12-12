package com.elioo.tenants.tenant;

import static com.elioo.tenants.tenant.TenantFixtures.CLOCK;
import static com.elioo.tenants.tenant.TenantFixtures.request;
import static com.elioo.tenants.tenant.TenantFixtures.settings;
import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static com.elioo.tenants.tenant.TenantFixtures.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.support.RegistryDatabase;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import tools.jackson.databind.json.JsonMapper;

/** The store and the history against the registry's Postgres, as the runtime user (the grants are part of the test). */
@DisplayName("TenantStore and TenantHistory")
class TenantStoreIntegrationTest {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    private static JdbcClient jdbc;
    private static TenantStore store;
    private static TenantHistory history;

    @BeforeAll
    static void connect() {
        DataSource dataSource = new DriverManagerDataSource(RegistryDatabase.POSTGRES.getJdbcUrl(), RegistryDatabase.RUNTIME,
                RegistryDatabase.RUNTIME_PASSWORD);
        jdbc = JdbcClient.create(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        JsonMapper mapper = JsonMapper.builder().build();
        store = new TenantStore(jdbc, tx, mapper, CLOCK);
        history = new TenantHistory(jdbc, mapper, CLOCK);
    }

    private static int count(String sql, String id) {
        return jdbc.sql(sql).param("id", id).query(Integer.class).single();
    }

    @Test
    @DisplayName("a tenant and the list are read on one connection: a pool of one serves them outside a transaction")
    void readsTakeOneConnection() {
        String slug = slug();
        store.insert(tenant(slug, "portal-" + slug + ".example.org"));
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(RegistryDatabase.POSTGRES.getJdbcUrl());
        config.setUsername(RegistryDatabase.RUNTIME);
        config.setPassword(RegistryDatabase.RUNTIME_PASSWORD);
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(1000);
        try (HikariDataSource single = new HikariDataSource(config)) {
            JdbcClient oneConnection = JdbcClient.create(single);
            TenantStore narrow = new TenantStore(oneConnection, new TransactionTemplate(new DataSourceTransactionManager(single)),
                    JsonMapper.builder().build(), CLOCK);

            assertThat(narrow.find(slug)).get().extracting(Tenant::hosts).asInstanceOf(InstanceOfAssertFactories.LIST)
                    .containsExactly(slug + ".example.org", "portal-" + slug + ".example.org");
            assertThat(narrow.list(null)).filteredOn(tenant -> tenant.id().equals(slug)).singleElement()
                    .satisfies(tenant -> assertThat(tenant.hosts()).hasSize(2));
        }
    }

    @Test
    @DisplayName("a tenant is stored with its hosts and read back as it was")
    void insertAndReadBack() {
        String slug = slug();
        Map<String, Placement> placements = new LinkedHashMap<>();
        placements.put("clinic", new Placement("main", Slug.schema(slug)));
        Tenant stored = new Tenant(slug, "Acme Clinics", EnumSet.of(TenantMode.REALM, TenantMode.API_CLIENT),
                new Identity("t-" + slug, null, List.of("api-" + slug)),
                List.of(slug + ".example.org", "portal-" + slug + ".example.org"), placements, TenantStatus.PROVISIONING,
                "waiting", "standard", new OffboardingPolicy(false, 30, 45, AuditRetention.parse("P2Y")), new Limits(75),
                new Tenant.FirstAdmin("admin", "admin@" + slug + ".example.org"), new Tenant.ApiClient("private-key-jwt", "https://keys.example.org/jwks"),
                Instant.parse("2026-12-08T10:00:00Z"), Instant.parse("2026-12-08T10:00:00Z"), null, null, null, 0);

        store.insert(stored);

        Tenant read = store.get(slug);
        assertThat(read).usingRecursiveComparison().ignoringFields("createdAt", "updatedAt").isEqualTo(stored);
        assertThat(read.createdAt()).isNotNull();
        assertThat(read.hosts()).containsExactly(slug + ".example.org", "portal-" + slug + ".example.org");
        assertThat(store.find(slug)).contains(read);
        assertThat(store.find("nobody-" + slug)).isEmpty();
        assertThat(store.list(TenantStatus.PROVISIONING)).extracting(Tenant::id).contains(slug);
        assertThat(store.list(TenantStatus.REMOVED)).extracting(Tenant::id).doesNotContain(slug);
        assertThat(store.list(null)).extracting(Tenant::id).contains(slug);
        assertThatThrownBy(() -> store.get("nobody-" + slug))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    @DisplayName("a tenant of an id that exists is a conflict, and nothing is written")
    void idClaimedTwiceIs409() {
        String slug = slug();
        store.insert(tenant(slug));
        String other = slug();

        Tenant twin = new Tenant(slug, "Twin", EnumSet.of(TenantMode.REALM), new Identity(null, null, List.of()),
                List.of(other + ".example.org"), Map.of(), TenantStatus.PROVISIONING, null, "standard",
                OffboardingPolicy.defaults(), new Limits(50), null, null, Instant.now(), Instant.now(), null, null, null, 0);
        assertThatThrownBy(() -> store.insert(twin)).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
            assertThat(e.getDetails()).startsWith("id: ");
        });
        assertThat(count("SELECT count(*) FROM registry.tenant_host WHERE host = :id", other + ".example.org")).isZero();
    }

    @Test
    @DisplayName("a host that belongs to another tenant is a 409 naming the host, in any case and with a trailing dot, with nothing written")
    void hostClaimedTwiceIs409InAnyCase() {
        String first = slug();
        String second = slug();
        store.insert(tenant(first));
        String claimed = first + ".example.org";

        // The request path normalizes the host: Acme.example.org. is acme.example.org.
        NewTenantRequest shouting = request(second, claimed.toUpperCase(java.util.Locale.ROOT) + ".");
        assertThat(shouting.violations(settings())).isEmpty();
        assertThatThrownBy(() -> store.insert(shouting.toTenant(settings(), CLOCK)))
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
                    assertThat(e.getDetails()).isEqualTo("hosts: " + claimed + " belongs to another tenant");
                });
        assertNothingWritten(second);

        // The store normalizes too, so a Tenant built by hand cannot slip a differently written host past the index.
        Tenant raw = new Tenant(second, "Raw", EnumSet.of(TenantMode.REALM), new Identity(null, null, List.of()),
                List.of(second + ".example.org", claimed.toUpperCase(java.util.Locale.ROOT) + "."), Map.of(),
                TenantStatus.PROVISIONING, null, "standard", OffboardingPolicy.defaults(), new Limits(50), null, null,
                Instant.now(), Instant.now(), null, null, null, 0);
        assertThatThrownBy(() -> store.insert(raw)).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
            assertThat(e.getDetails()).contains(claimed);
        });
        assertNothingWritten(second);
        assertThat(store.get(first).hosts()).containsExactly(claimed);
    }

    private static void assertNothingWritten(String slug) {
        assertThat(store.find(slug)).as("tenant row").isEmpty();
        assertThat(count("SELECT count(*) FROM registry.tenant_host WHERE tenant_id = :id", slug)).as("host rows").isZero();
    }

    @Test
    @DisplayName("every update bumps the version and the update time, and a change of hosts replaces them")
    void updateBumpsVersion() {
        String slug = slug();
        String other = slug();
        store.insert(tenant(slug));
        store.insert(tenant(other));
        Tenant before = store.get(slug);
        assertThat(before.version()).isZero();

        Tenant active = store.update(slug, t -> withStatus(t, TenantStatus.ACTIVE, "ready", List.of(slug + ".example.org", "extra-" + slug + ".example.org")));
        assertThat(active.version()).isEqualTo(1);
        assertThat(active.updatedAt()).isAfter(before.updatedAt());
        assertThat(store.get(slug)).isEqualTo(active);
        assertThat(active.status()).isEqualTo(TenantStatus.ACTIVE);
        assertThat(active.statusReason()).isEqualTo("ready");
        assertThat(active.hosts()).containsExactly(slug + ".example.org", "extra-" + slug + ".example.org");

        Tenant again = store.update(slug, t -> withStatus(t, TenantStatus.SUSPENDED, "paused", List.of("extra-" + slug + ".example.org")));
        assertThat(again.version()).isEqualTo(2);
        assertThat(again.updatedAt()).isAfter(active.updatedAt());
        assertThat(store.get(slug).hosts()).containsExactly("extra-" + slug + ".example.org");

        // Taking over another tenant's host in an update is the same 409.
        assertThatThrownBy(() -> store.update(slug, t -> withStatus(t, t.status(), t.statusReason(), List.of(other + ".example.org"))))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(store.get(slug).version()).isEqualTo(2);

        assertThatThrownBy(() -> store.update("nobody-" + slug, t -> t))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    private static Tenant withStatus(Tenant t, TenantStatus status, String reason, List<String> hosts) {
        return new Tenant(t.id(), t.name(), t.modes(), t.identity(), hosts, t.placements(), status, reason, t.plan(),
                t.offboarding(), t.limits(), t.firstAdmin(), t.apiClient(), t.createdAt(), t.updatedAt(),
                t.offboardingStartedAt(), t.handedOverAt(), t.removedAt(), t.version());
    }

    @Test
    @DisplayName("the history keeps what was recorded in order, and the runtime user cannot change or remove a row")
    void historyIsAppendOnly() throws SQLException {
        String slug = slug();
        store.insert(tenant(slug));
        history.record(slug, "alice", "created", Map.of("modes", List.of("realm")));
        history.record(slug, "engine", "step.done", Map.of("step", "database"));

        List<TenantHistory.HistoryRow> rows = history.of(slug);
        assertThat(rows).extracting(TenantHistory.HistoryRow::action).containsExactly("created", "step.done");
        assertThat(rows).extracting(TenantHistory.HistoryRow::actor).containsExactly("alice", "engine");
        assertThat(rows.get(1).detail()).containsEntry("step", "database");
        assertThat(rows.get(0).at()).isBeforeOrEqualTo(rows.get(1).at());
        assertThatThrownBy(() -> history.record(slug, "alice", "oops", Map.of("password", "zq9v")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("zq9v");
        assertThat(history.of(slug)).hasSize(2);

        try (Connection connection = RegistryDatabase.asRuntime(); Statement statement = connection.createStatement()) {
            for (String sql : new String[] {
                "UPDATE registry.tenant_history SET actor = 'mallory' WHERE tenant_id = '" + slug + "'",
                "DELETE FROM registry.tenant_history WHERE tenant_id = '" + slug + "'"}) {
                assertThatThrownBy(() -> statement.execute(sql)).isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).as(sql).isEqualTo(INSUFFICIENT_PRIVILEGE));
            }
        }
        assertThat(history.of(slug)).hasSize(2);
    }
}
