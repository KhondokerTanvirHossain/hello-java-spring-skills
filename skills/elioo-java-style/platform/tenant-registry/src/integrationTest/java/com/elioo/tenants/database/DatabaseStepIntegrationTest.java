package com.elioo.tenants.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Context;
import com.elioo.tenants.config.RegistryProperties.Database;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepErrors;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.support.ContextDatabase;
import com.elioo.tenants.tenant.Placement;
import com.elioo.tenants.tenant.Slug;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantFixtures;

/** The database steps against two context databases, bootstrapped as a DBA does (plan 1's bootstrap.sql, then the registry's). */
@DisplayName("Database steps")
class DatabaseStepIntegrationTest {

    private static final String CONTEXT = "clinic";
    private static final List<String> SERVICES = List.of("appointment", "billing");

    private static ContextDatabase shared;
    private static ContextDatabase acmeDb;
    private static ContextDatabases databases;
    private static DatabaseProvisioner provisioner;
    private static RegistryProperties settings;

    @BeforeAll
    static void start() {
        shared = new ContextDatabase().start();
        acmeDb = new ContextDatabase().start();
        Map<String, Database> aliases = Map.of(
                "shared-1", new Database(shared.jdbcUrl(), ContextDatabase.PROVISIONER, ContextDatabase.PROVISIONER_PASSWORD),
                "acme-db", new Database(acmeDb.jdbcUrl(), ContextDatabase.PROVISIONER, ContextDatabase.PROVISIONER_PASSWORD));
        RegistryProperties base = TenantFixtures.settings();
        settings = new RegistryProperties(aliases, Map.of(CONTEXT, new Context("shared-1", SERVICES)), base.baseDomain(),
                base.keycloak(), base.flags(), base.audit(), base.defaultRequestsPerSecond(), Duration.ofMinutes(15),
                Duration.ofHours(6), Duration.ofSeconds(5));
        databases = new ContextDatabases(settings);
        provisioner = new DatabaseProvisioner(databases);
    }

    @AfterAll
    static void stop() {
        databases.close();
        shared.close();
        acmeDb.close();
    }

    private static String slug() {
        return "a" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String rw(String slug) {
        return Slug.role(slug, CONTEXT, false);
    }

    private static String ro(String slug) {
        return Slug.role(slug, CONTEXT, true);
    }

    private static void exec(Connection connection, String... statements) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    /** The migrator creates a table in the tenant schema as tenant_owner, with one row, as the migration run does. */
    private static void createTable(String slug) throws SQLException {
        try (Connection connection = shared.connectAs("migrator_appointment")) {
            exec(connection, "SET ROLE tenant_owner",
                    "CREATE TABLE " + Slug.schema(slug) + ".visit (id serial PRIMARY KEY, note text)",
                    "INSERT INTO " + Slug.schema(slug) + ".visit (note) VALUES ('first')");
        }
    }

    private static int count(Connection connection, String sql, Object... args) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static String sqlState(SQLException e) {
        return e.getSQLState();
    }

    @Test
    @DisplayName("the schema is owned by tenant_owner")
    void schemaOwnedByTenantOwner() throws Exception {
        String slug = slug();
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        try (Connection connection = shared.superuser(); var statement = connection.prepareStatement(
                "SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = ?")) {
            statement.setString(1, Slug.schema(slug));
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("tenant_owner");
            }
        }
    }

    @Test
    @DisplayName("the app login can SET ROLE to a tenant role but does not inherit it")
    void appLoginCanSetRoleButDoesNotInherit() throws Exception {
        String slug = slug();
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        createTable(slug);
        try (Connection connection = shared.connectAs("app_appointment")) {
            assertThatThrownBy(() -> exec(connection, "SELECT * FROM " + Slug.schema(slug) + ".visit"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(sqlState(e)).isIn("42501", "42P01"));
            exec(connection, "SET ROLE " + rw(slug));
            assertThat(count(connection, "SELECT count(*) FROM " + Slug.schema(slug) + ".visit")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a table created later needs no grant of its own")
    void newTableNeedsNoGrantOfItsOwn() throws Exception {
        String slug = slug();
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        createTable(slug);
        String table = Slug.schema(slug) + ".visit";
        try (Connection connection = shared.connectAs("app_billing")) {
            exec(connection, "SET ROLE " + rw(slug), "INSERT INTO " + table + " (note) VALUES ('second')",
                    "UPDATE " + table + " SET note = 'x'", "DELETE FROM " + table + " WHERE id = 2");
            assertThat(count(connection, "SELECT count(*) FROM " + table)).isEqualTo(1);
            exec(connection, "SELECT nextval('" + table + "_id_seq')");
            exec(connection, "RESET ROLE", "SET ROLE " + ro(slug));
            assertThat(count(connection, "SELECT count(*) FROM " + table)).isEqualTo(1);
            assertThatThrownBy(() -> exec(connection, "INSERT INTO " + table + " (note) VALUES ('no')"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(sqlState(e)).isEqualTo("42501"));
        }
    }

    @Test
    @DisplayName("another tenant's schema is denied")
    void otherTenantSchemaDenied() throws Exception {
        String acme = slug();
        String beta = slug();
        provisioner.provision("shared-1", acme, CONTEXT, SERVICES);
        provisioner.provision("shared-1", beta, CONTEXT, SERVICES);
        createTable(beta);
        try (Connection connection = shared.connectAs("app_appointment")) {
            exec(connection, "SET ROLE " + rw(acme));
            assertThatThrownBy(() -> exec(connection, "SELECT * FROM " + Slug.schema(beta) + ".visit"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(sqlState(e)).isEqualTo("42501"));
        }
    }

    @Test
    @DisplayName("running provision twice is no error and no second grant")
    void databaseStepRunsTwice() throws Exception {
        String slug = slug();
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        List<String> first = memberships(shared, slug);
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        assertThat(memberships(shared, slug)).isEqualTo(first).isNotEmpty();
        assertThat(defaultAcls(shared, slug)).hasSize(2);
        // the same through the step, which a retry runs again
        Tenant tenant = tenantAt(slug, "shared-1");
        DatabaseStep step = new DatabaseStep(provisioner, settings);
        assertThat(step.run(tenant, run(Process.PROVISION, "database"))).isInstanceOf(StepResult.Done.class);
        assertThat(step.run(tenant, run(Process.PROVISION, "database"))).isInstanceOf(StepResult.Done.class);
        assertThat(memberships(shared, slug)).isEqualTo(first);
    }

    @Test
    @DisplayName("each context goes to its placement")
    void eachContextGoesToItsPlacement() throws Exception {
        String slug = slug();
        Tenant tenant = tenantAt(slug, "acme-db");
        assertThat(new DatabaseStep(provisioner, settings).run(tenant, run(Process.PROVISION, "database")))
                .isInstanceOf(StepResult.Done.class);
        try (Connection onAcme = acmeDb.superuser(); Connection onShared = shared.superuser()) {
            assertThat(count(onAcme, "SELECT count(*) FROM pg_namespace WHERE nspname = ?", Slug.schema(slug))).isEqualTo(1);
            assertThat(count(onShared, "SELECT count(*) FROM pg_namespace WHERE nspname = ?", Slug.schema(slug))).isZero();
        }
    }

    @Test
    @DisplayName("drop leaves no schema, no role, no grant, and a second drop is a no-op")
    void dropLeavesNoSchemaNoRoleNoGrant() throws Exception {
        String slug = slug();
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        createTable(slug);
        provisioner.drop("shared-1", slug, CONTEXT);
        assertNothingLeft(slug);
        provisioner.drop("shared-1", slug, CONTEXT);
        assertNothingLeft(slug);
        Tenant tenant = tenantAt(slug, "shared-1");
        assertThat(new DropDatabaseStep(provisioner).run(tenant, run(Process.OFFBOARD, "drop-database")))
                .isInstanceOf(StepResult.Done.class);
        assertNothingLeft(slug);
    }

    private void assertNothingLeft(String slug) throws SQLException {
        try (Connection connection = shared.superuser()) {
            assertThat(count(connection, "SELECT count(*) FROM pg_namespace WHERE nspname = ?", Slug.schema(slug))).isZero();
            assertThat(count(connection, "SELECT count(*) FROM pg_roles WHERE rolname IN (?, ?)", rw(slug), ro(slug))).isZero();
            assertThat(count(connection, "SELECT count(*) FROM pg_default_acl WHERE defaclacl::text LIKE ?",
                    "%" + Slug.schema(slug) + "__%")).isZero();
            assertThat(count(connection, "SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid IN (m.roleid, m.member, m.grantor)"
                    + " WHERE r.rolname IN (?, ?)", rw(slug), ro(slug))).isZero();
        }
        assertThat(memberships(shared, slug)).isEmpty();
        assertThat(defaultAcls(shared, slug)).isEmpty();
    }

    @Test
    @DisplayName("drop leaves other tenants alone")
    void dropLeavesOtherTenantsAlone() throws Exception {
        String acme = slug();
        String beta = slug();
        provisioner.provision("shared-1", acme, CONTEXT, SERVICES);
        provisioner.provision("shared-1", beta, CONTEXT, SERVICES);
        createTable(beta);
        List<String> before = memberships(shared, beta);
        provisioner.drop("shared-1", acme, CONTEXT);
        assertThat(memberships(shared, beta)).isEqualTo(before);
        assertThat(defaultAcls(shared, beta)).hasSize(2);
        try (Connection connection = shared.connectAs("app_appointment")) {
            exec(connection, "SET ROLE " + rw(beta));
            assertThat(count(connection, "SELECT count(*) FROM " + Slug.schema(beta) + ".visit")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("the same grants as plan 1's provision-tenant.sql")
    void sameGrantsAsThePlanOneReference() throws Exception {
        String acme = slug();
        String beta = slug();
        provisioner.provision("shared-1", acme, CONTEXT, SERVICES);
        String script = resource("/tenancy/provision-tenant.sql");
        for (String service : SERVICES) {
            String sql = script.replace("${slug}", beta).replace("${schema}", Slug.schema(beta))
                    .replace("${context}", CONTEXT).replace("${service}", service);
            shared.asSuperuser(sql);
        }
        assertThat(normalized(memberships(shared, acme), acme)).isEqualTo(normalized(memberships(shared, beta), beta)).isNotEmpty();
        assertThat(normalized(defaultAcls(shared, acme), acme)).isEqualTo(normalized(defaultAcls(shared, beta), beta)).hasSize(2);
        assertThat(normalized(owners(acme), acme)).isEqualTo(normalized(owners(beta), beta)).hasSize(1);
    }

    @Test
    @DisplayName("a ref table is readable through the tenant role")
    void refReadableThroughTheTenantRole() throws Exception {
        String slug = slug();
        provisioner.provision("shared-1", slug, CONTEXT, SERVICES);
        try (Connection connection = shared.connectAs("migrator_appointment")) {
            exec(connection, "CREATE TABLE IF NOT EXISTS ref.code (id int PRIMARY KEY)", "INSERT INTO ref.code VALUES (7) ON CONFLICT DO NOTHING");
        }
        try (Connection connection = shared.connectAs("app_appointment")) {
            exec(connection, "SET ROLE " + ro(slug));
            assertThat(count(connection, "SELECT count(*) FROM ref.code")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("a refusal of the database fails the step with the alias and the SQLState, and a bad record names what is wrong")
    void stepErrorsSayWhatFailed() {
        String slug = slug();
        // No login app_nobody exists: the grant to it is refused (42704), and the whole provisioning rolls back.
        assertThatThrownBy(() -> provisioner.provision("shared-1", slug, CONTEXT, List.of("nobody")))
                .isInstanceOfSatisfying(StepFailedException.class, e -> assertThat(StepErrors.describe(e))
                        .isEqualTo("StepFailedException: the context database 'shared-1' refused: SQLState 42704"));
        Tenant unknownContext = TenantFixtures.tenant(slug).withPlacements(Map.of("ledger", new Placement("shared-1", Slug.schema(slug))));
        assertThatThrownBy(() -> new DatabaseStep(provisioner, settings).run(unknownContext, run(Process.PROVISION, "database")))
                .isInstanceOfSatisfying(StepFailedException.class, e -> assertThat(StepErrors.describe(e))
                        .isEqualTo("StepFailedException: context 'ledger' is not configured"));
        Tenant wrongSchema = TenantFixtures.tenant(slug).withPlacements(Map.of(CONTEXT, new Placement("shared-1", "t_other")));
        assertThatThrownBy(() -> new DatabaseStep(provisioner, settings).run(wrongSchema, run(Process.PROVISION, "database")))
                .isInstanceOfSatisfying(StepFailedException.class, e -> assertThat(StepErrors.describe(e))
                        .contains("names a schema that is not the tenant's schema"));
    }

    @Test
    @DisplayName("an unknown alias is refused")
    void unknownAliasRefused() {
        assertThatThrownBy(() -> databases.of("nowhere")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a name Slug would not build is refused before any SQL")
    void badNamesRefused() {
        assertThatThrownBy(() -> provisioner.provision("shared-1", "x\"; drop schema public; --", CONTEXT, SERVICES))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provisioner.provision("shared-1", "fine", "bad context", SERVICES))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Tenant tenantAt(String slug, String alias) {
        return TenantFixtures.tenant(slug).withPlacements(Map.of(CONTEXT, new Placement(alias, Slug.schema(slug))));
    }

    private static StepRun run(Process process, String step) {
        return new StepRun(process, step, 1, TenantFixtures.now(), null);
    }

    /** Every membership row that involves a tenant role of the slug, apart from the provisioner's own, as comparable text. */
    private static List<String> memberships(ContextDatabase db, String slug) throws SQLException {
        String sql = "SELECT r.rolname || ' <- ' || m.rolname || ' admin=' || a.admin_option || ' inherit=' || a.inherit_option"
                + " || ' set=' || a.set_option FROM pg_auth_members a JOIN pg_roles r ON r.oid = a.roleid"
                + " JOIN pg_roles m ON m.oid = a.member WHERE (r.rolname IN (?, ?) OR m.rolname IN (?, ?))"
                + " AND m.rolname <> 'tenant_provisioner' ORDER BY 1";
        List<String> rows = new ArrayList<>();
        try (Connection connection = db.superuser(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, rw(slug));
            statement.setString(2, ro(slug));
            statement.setString(3, rw(slug));
            statement.setString(4, ro(slug));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1));
                }
            }
        }
        return rows;
    }

    private static List<String> defaultAcls(ContextDatabase db, String slug) throws SQLException {
        String sql = "SELECT pg_get_userbyid(d.defaclrole) || ' in ' || n.nspname || ' ' || d.defaclobjtype::text || ' ' || d.defaclacl::text"
                + " FROM pg_default_acl d JOIN pg_namespace n ON n.oid = d.defaclnamespace WHERE n.nspname = ? ORDER BY 1";
        List<String> rows = new ArrayList<>();
        try (Connection connection = db.superuser(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, Slug.schema(slug));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1));
                }
            }
        }
        return rows;
    }

    private static List<String> owners(String slug) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection connection = shared.superuser(); var statement = connection.prepareStatement(
                "SELECT nspname || ' owned by ' || pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = ?")) {
            statement.setString(1, Slug.schema(slug));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1));
                }
            }
        }
        return rows;
    }

    /** The rows with the tenant's names replaced by one placeholder, sorted, so two tenants compare. */
    private static TreeSet<String> normalized(List<String> rows, String slug) {
        TreeSet<String> out = new TreeSet<>();
        rows.forEach(row -> out.add(row.replace(Slug.schema(slug), "t_X")));
        return out;
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = DatabaseStepIntegrationTest.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException(path + " is not on the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
