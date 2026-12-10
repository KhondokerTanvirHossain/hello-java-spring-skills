package com.elioo.appointment.core.migrate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Objects;

import org.springframework.core.env.Environment;

import lombok.extern.slf4j.Slf4j;

/**
 * The plan of a service without tenancy (P51): the master changelog over the service's own JDBC URL, as
 * {@code elioo.migrate.username}, then {@link MigrationSteps#afterDatabase} on the same connection. The
 * URL is {@code spring.liquibase.url} (the reactive stack, whose application has no JDBC DataSource),
 * else {@code spring.datasource.url}. Only the changesets of {@code spring.liquibase.contexts} run, as they do when Liquibase
 * runs at start-up (every context when the property is unset).
 *
 * <p>One INFO line for the schema, {@code Migrated: database=main, status=<succeeded|failed>, ...,
 * changesets=<n>, ms=<n>}, then the summary. A failure is named by the error's class, never its message.
 */
@Slf4j
public final class SingleSchemaMigrationPlan implements MigrationPlan {

    /** The service's master changelog (GUIDE §10). */
    static final String CHANGELOG = "db/changelog/db.changelog-master.yaml";

    private final MigrateProperties properties;
    private final MigrationSteps steps;
    private final Environment environment;

    public SingleSchemaMigrationPlan(MigrateProperties properties, MigrationSteps steps, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.steps = Objects.requireNonNull(steps, "steps");
        this.environment = Objects.requireNonNull(environment, "environment");
    }

    @Override
    public int deploy() {
        long start = System.nanoTime();
        try (Connection migrator = connect()) {
            int changesets = ChangelogRunner.update(migrator, CHANGELOG, null, null,
                    environment.getProperty("spring.liquibase.contexts"), properties.lockWait());
            steps.afterDatabase(migrator, MigrationStep.MAIN);
            log.info("Migrated: database={}, status=succeeded, changesets={}, ms={}", MigrationStep.MAIN, changesets,
                    millisSince(start));
            log.info("Migrate deploy: schemas=1, succeeded=1, failed=0, ms={}", millisSince(start));
            return 0;
        } catch (SQLException | RuntimeException e) {
            log.error("Migrated: database={}, status=failed, error={}, ms={}", MigrationStep.MAIN,
                    ChangelogRunner.errorOf(e), millisSince(start));
            log.info("Migrate deploy: schemas=1, succeeded=0, failed=1, ms={}", millisSince(start));
            return 1;
        }
    }

    @Override
    public boolean watches() {
        return false;
    }

    @Override
    public void watch() {
        throw new UnsupportedOperationException("A service without tenancy has nothing to watch");
    }

    private Connection connect() throws SQLException {
        String url = environment.getProperty("spring.liquibase.url");
        if (url == null || url.isBlank()) {
            url = environment.getProperty("spring.datasource.url");
        }
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("No JDBC URL: spring.liquibase.url or spring.datasource.url");
        }
        return DriverManager.getConnection(url, properties.username(), properties.password());
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
