package com.elioo.appointment.core.migrate;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import liquibase.Contexts;
import liquibase.GlobalConfiguration;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.Scope;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.DatabaseChangeLog;
import liquibase.changelog.visitor.AbstractChangeExecListener;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.CommandExecutionException;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * Runs a changelog over a connection, as the migrator, without Boot's Liquibase auto-configuration (P51,
 * R6). The connection stays open and in the mode it came in: the caller goes on with it
 * ({@link MigrationStep}s), and closes it.
 */
public final class ChangelogRunner {

    private ChangelogRunner() {
    }

    /** A changelog that could not be applied; the cause is Liquibase's own error, never logged by message. */
    public static final class ChangelogFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ChangelogFailedException(Throwable cause) {
            super("The changelog failed", cause);
        }
    }

    /**
     * Applies {@code changelog} over {@code con}.
     *
     * @param changelog       a classpath resource, for example {@code db/changelog/db.changelog-master.yaml}
     * @param defaultSchema   where unqualified names go; {@code null} is Liquibase's default
     * @param liquibaseSchema where {@code databasechangelog} lives; {@code null} is Liquibase's default
     * @param lockWait        how long to wait for the changelog lock (whole minutes, at least one)
     * @return how many changesets this run applied, of every Liquibase context
     * @throws ChangelogFailedException the changelog could not be applied
     */
    public static int update(Connection con, String changelog, String defaultSchema, String liquibaseSchema,
            Duration lockWait) {
        return update(con, changelog, defaultSchema, liquibaseSchema, null, lockWait);
    }

    /**
     * As {@link #update(Connection, String, String, String, Duration)}, restricted to the Liquibase {@code contexts}
     * ({@code spring.liquibase.contexts}'s value: a comma-separated list; {@code null} or blank is every context).
     */
    public static int update(Connection con, String changelog, String defaultSchema, String liquibaseSchema,
            String contexts, Duration lockWait) {
        AtomicInteger applied = new AtomicInteger();
        boolean autoCommit = true;
        try {
            autoCommit = con.getAutoCommit();
            Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(con));
            if (defaultSchema != null) {
                database.setDefaultSchemaName(defaultSchema);
            }
            if (liquibaseSchema != null) {
                database.setLiquibaseSchemaName(liquibaseSchema);
            }
            long minutes = Math.max(1, (lockWait.toSeconds() + 59) / 60);
            Scope.child(Map.<String, Object>of(GlobalConfiguration.CHANGELOGLOCK_WAIT_TIME.getKey(), minutes), () -> {
                // Not closed: closing Liquibase closes the connection, which the caller still needs.
                Liquibase liquibase = new Liquibase(changelog, new ClassLoaderResourceAccessor(), database);
                liquibase.setChangeExecListener(new AbstractChangeExecListener() {
                    @Override
                    public void ran(ChangeSet changeSet, DatabaseChangeLog databaseChangeLog, Database db,
                            ChangeSet.ExecType execType) {
                        if (execType == ChangeSet.ExecType.EXECUTED || execType == ChangeSet.ExecType.RERAN) {
                            applied.incrementAndGet();
                        }
                    }
                });
                liquibase.update(contexts == null || contexts.isBlank() ? new Contexts() : new Contexts(contexts),
                        new LabelExpression());
            });
            return applied.get();
        } catch (Exception e) {
            rollBack(con);
            throw new ChangelogFailedException(e);
        } finally {
            restore(con, autoCommit);
        }
    }

    /**
     * What a log line or a migration report may say about a failure: the error's class, under this runner's wrapper and
     * Liquibase's command wrapper ({@code CommandExecutionException}), so a held changelog lock reads
     * {@code LockException}.
     */
    public static String errorOf(Throwable e) {
        Throwable named = e;
        while ((named instanceof ChangelogFailedException || named instanceof CommandExecutionException)
                && named.getCause() != null) {
            named = named.getCause();
        }
        return ErrorCodes.of(named);
    }

    private static void rollBack(Connection con) {
        try {
            if (!con.getAutoCommit()) {
                con.rollback();
            }
        } catch (SQLException ignored) {
            // The caller closes the connection; there is nothing more to undo.
        }
    }

    private static void restore(Connection con, boolean autoCommit) {
        try {
            if (con.getAutoCommit() != autoCommit) {
                con.setAutoCommit(autoCommit);
            }
        } catch (SQLException ignored) {
            // A connection that cannot say its mode is closed or broken; the caller finds out on its next statement.
        }
    }
}
