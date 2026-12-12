package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import com.elioo.appointment.core.migrate.MigrationStep;
import com.elioo.appointment.core.migrate.MigrationSteps;
import com.elioo.appointment.core.tenancy.TenancyProperties;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantMigrationPlan;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * How long a deploy takes across many tenant schemas (P51, T§6a): {@code schemas} schemas {@code t_s001...} on one database,
 * migrated by {@link TenantMigrationPlan#deploy()} once per parallelism value, each time into schemas that hold no
 * Liquibase history yet (a database of its own per value, dropped after it). The tenant changelog is the service's own, the
 * {@code ref/} and {@code platform/} ones the kit's. Every run prints {@code scale: schemas=<n> parallelism=<p> ms=<total>
 * p50=<ms> p95=<ms>}: the total is the whole {@code deploy()} (shared changelogs included), p50 and p95 are the per-schema
 * times the plan logs. The Postgres is a Testcontainer on the machine that runs the test, so the numbers are relative:
 * the controller records them with the machine. Tagged {@code scale}: only {@code migrateScale} runs it
 * ({@code -Pschemas=300 -Pparallelism=1,4,8,16}), never {@code integrationTest}.
 */
@Tag("scale")
@DisplayName("Migrate time across tenant schemas")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
class MigrateScaleIntegrationTest {

    private static final String SHARED = TenancySql.SHARED_ALIAS;
    private static final int SCHEMAS = Integer.getInteger("scale.schemas", 300);
    private static final List<Integer> PARALLELISM = Arrays.stream(System.getProperty("scale.parallelism", "1,4,8,16").split(","))
            .map(String::trim).map(Integer::valueOf).toList();
    private static final Pattern TENANT_LINE = Pattern.compile(
            "Migrated: tenant=(s\\d+), context=\\w+, database=[a-z0-9-]+, status=succeeded, changesets=\\d+, ms=(\\d+)");

    @Test
    @DisplayName("migrates the schemas at each parallelism, all of them, and reports the time")
    void migratesEverySchemaAtEachParallelism() throws SQLException {
        List<String> slugs = new ArrayList<>();
        for (int i = 1; i <= SCHEMAS; i++) {
            slugs.add("s%03d".formatted(i));
        }
        for (int parallelism : PARALLELISM) {
            String database = TenancySql.freshDatabase("migrate_scale");
            try {
                TenancySql.provision(database, slugs.toArray(String[]::new));
                assertThat(historyTables(database)).as("fresh schemas hold no Liquibase history").isZero();
                migrateAndReport(database, slugs, parallelism);
                assertThat(historyTables(database)).as("every schema holds its Liquibase history").isEqualTo(SCHEMAS);
            } finally {
                dropDatabase(database);
            }
        }
    }

    private void migrateAndReport(String database, List<String> slugs, int parallelism) {
        TenancyProperties tenancy = TenancySql.tenancy(Map.of(SHARED, database));
        TenantSchemaMigrator migrator = new TenantSchemaMigrator(tenancy, TenancySql.migrate(parallelism), TenancySql.SERVICE,
                Clock.systemUTC(), new MigrationSteps(new DefaultListableBeanFactory().getBeanProvider(MigrationStep.class)),
                TenantSchemaMigrator.TENANT_CHANGELOG);
        TenantDirectory directory = new TenantDirectory();
        slugs.forEach(slug -> directory.apply(slug, """
                {"id": "%s", "modes": ["realm"], "status": "active",
                 "placements": {"%s": {"database": "%s", "schema": "%s"}},
                 "updatedAt": "2026-12-09T09:00:00Z"}""".formatted(slug, TenancySql.CONTEXT, SHARED, TenantNames.schema(slug))));
        directory.markCaughtUp();
        TenantMigrationPlan plan = new TenantMigrationPlan(migrator, directory, tenancy, TenancySql.migrate(parallelism));

        Logger planLog = (Logger) LoggerFactory.getLogger(TenantMigrationPlan.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        planLog.setLevel(Level.INFO);
        planLog.addAppender(logged);
        int exit;
        long start = System.nanoTime();
        try {
            exit = plan.deploy();
        } finally {
            planLog.detachAppender(logged);
        }
        long totalMillis = (System.nanoTime() - start) / 1_000_000;

        List<Long> perSchema = new ArrayList<>();
        for (ILoggingEvent event : List.copyOf(logged.list)) {
            Matcher matcher = TENANT_LINE.matcher(event.getFormattedMessage());
            if (matcher.matches()) {
                perSchema.add(Long.valueOf(matcher.group(2)));
            }
        }
        assertThat(exit).as("deploy exit").isZero();
        assertThat(perSchema).as("schemas that succeeded").hasSize(SCHEMAS);
        Collections.sort(perSchema);
        System.out.println("scale: schemas=%d parallelism=%d ms=%d p50=%d p95=%d".formatted(SCHEMAS, parallelism, totalMillis,
                percentile(perSchema, 50), percentile(perSchema, 95)));
    }

    /** Nearest rank. */
    private static long percentile(List<Long> sorted, int percent) {
        int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /** How many tenant schemas hold Liquibase's history table. */
    private static int historyTables(String database) throws SQLException {
        try (Connection connection = TenancySql.superuser(database); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema LIKE 't\\_s%' AND table_name = 'databasechangelog'")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void dropDatabase(String database) throws SQLException {
        try (Connection connection = TenancySql.superuser(null); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }
}
