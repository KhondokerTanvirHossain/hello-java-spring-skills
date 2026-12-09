package {{root}}.core.tenancy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

import {{root}}.core.migrate.MigrateProperties;
import {{root}}.core.migrate.MigrationPlan;

import lombok.extern.slf4j.Slf4j;

/**
 * The migrate plan of a service with tenancy (P51, R7, R19). {@link #deploy}:
 * <ol>
 *   <li>waits for the tenant directory to catch up, at most {@code elioo.migrate.directory-timeout}; past it the run
 *       fails (1) before any database is touched;</li>
 *   <li>applies {@code ref/} and {@code platform/} to every database alias, each followed by the steps'
 *       {@code afterDatabase} ({@link TenantSchemaMigrator#migrateShared});</li>
 *   <li>applies {@code tenant/} to the schema of every tenant the directory places in this context and has not removed,
 *       at most {@code elioo.migrate.parallelism} at once (a virtual thread per schema behind a semaphore). A tenant on a
 *       database whose shared changelogs failed is not attempted, and fails with that database's error.</li>
 * </ol>
 * One INFO line per database, {@code Migrated: database=<alias>, status=<succeeded|failed>, changesets=<n>, ms=<n>},
 * one per tenant schema, {@code Migrated: tenant=<slug>, context=<c>, database=<alias>, status=<succeeded|failed>,
 * changesets=<n>, ms=<n>}, a failed line ending in {@code , error=<class>}, then {@code Migrate deploy: schemas=<n>,
 * succeeded=<n>, failed=<n>, ms=<n>} over the tenant schemas. 0 when nothing failed, else 1. This plan deploys only:
 * it has nothing to watch yet.
 */
@Slf4j
public final class TenantMigrationPlan implements MigrationPlan {

    private static final long DIRECTORY_POLL_MILLIS = 50;

    private final TenantSchemaMigrator migrator;
    private final TenantDirectory directory;
    private final TenancyProperties tenancy;
    private final MigrateProperties migrate;

    public TenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory, TenancyProperties tenancy,
            MigrateProperties migrate) {
        this.migrator = Objects.requireNonNull(migrator, "migrator");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.tenancy = Objects.requireNonNull(tenancy, "tenancy");
        this.migrate = Objects.requireNonNull(migrate, "migrate");
    }

    @Override
    public int deploy() {
        long start = System.nanoTime();
        try {
            if (!awaitDirectory(migrate.directoryTimeout())) {
                log.error("Migrate deploy: tenant directory not caught up, timeoutMs={}",
                        migrate.directoryTimeout().toMillis());
                return 1;
            }
            Map<String, String> failedDatabases = migrateDatabases();
            List<MigrationResult> results = migrateTenants(failedDatabases);
            long failed = results.stream().filter(result -> result.status() == MigrationResult.Status.FAILED).count();
            log.info("Migrate deploy: schemas={}, succeeded={}, failed={}, ms={}", results.size(), results.size() - failed,
                    failed, millisSince(start));
            return failed == 0 && failedDatabases.isEmpty() ? 0 : 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Migrate deploy: interrupted, ms={}", millisSince(start));
            return 1;
        }
    }

    @Override
    public boolean watches() {
        return false;
    }

    @Override
    public void watch() {
        throw new UnsupportedOperationException("This plan deploys only");
    }

    private boolean awaitDirectory(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!directory.caughtUp()) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            Thread.sleep(DIRECTORY_POLL_MILLIS);
        }
        return true;
    }

    /** {@code ref/} and {@code platform/} on every alias, one after another; the aliases that failed, with their error. */
    private Map<String, String> migrateDatabases() {
        Map<String, String> failed = new LinkedHashMap<>();
        for (String alias : tenancy.databases().keySet()) {
            long start = System.nanoTime();
            try {
                int changesets = migrator.migrateShared(alias);
                log.info("Migrated: database={}, status=succeeded, changesets={}, ms={}", alias, changesets,
                        millisSince(start));
            } catch (RuntimeException e) {
                String error = TenantSchemaMigrator.errorOf(e);
                failed.put(alias, error);
                log.info("Migrated: database={}, status=failed, changesets=0, ms={}, error={}", alias, millisSince(start),
                        error);
            }
        }
        return failed;
    }

    /** Every placed tenant not removed, by slug, {@code parallelism} at once; each result logged as it ends. */
    private List<MigrationResult> migrateTenants(Map<String, String> failedDatabases) throws InterruptedException {
        String context = tenancy.context();
        List<TenantRecord> tenants = directory.all().stream()
                .filter(tenant -> tenant.status() != TenantStatus.REMOVED)
                .filter(tenant -> tenant.placementFor(context).isPresent())
                .sorted(Comparator.comparing(TenantRecord::id))
                .toList();
        Semaphore permits = new Semaphore(migrate.parallelism());
        List<Future<MigrationResult>> running = new ArrayList<>();
        try (ExecutorService schemas = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("elioo-migrate-", 0).factory())) {
            for (TenantRecord tenant : tenants) {
                running.add(schemas.submit(() -> {
                    permits.acquireUninterruptibly();
                    try {
                        return logged(migrateOne(tenant, failedDatabases));
                    } finally {
                        permits.release();
                    }
                }));
            }
            List<MigrationResult> results = new ArrayList<>();
            for (Future<MigrationResult> result : running) {
                results.add(result.get());
            }
            return results;
        } catch (ExecutionException e) {
            // migrateTenant never throws; only an Error gets here.
            throw new IllegalStateException("A schema's migration did not end", e.getCause());
        }
    }

    private MigrationResult migrateOne(TenantRecord tenant, Map<String, String> failedDatabases) {
        String alias = tenant.placementFor(tenancy.context()).map(TenantRecord.Placement::database).orElse(null);
        String databaseError = alias == null ? null : failedDatabases.get(alias);
        return databaseError == null ? migrator.migrateTenant(tenant) : migrator.notMigrated(tenant, alias, databaseError);
    }

    private static MigrationResult logged(MigrationResult result) {
        if (result.status() == MigrationResult.Status.SUCCEEDED) {
            log.info("Migrated: tenant={}, context={}, database={}, status={}, changesets={}, ms={}", result.tenantId(),
                    result.context(), result.database(), result.status().json(), result.changesets(), result.millis());
        } else {
            log.info("Migrated: tenant={}, context={}, database={}, status={}, changesets={}, ms={}, error={}",
                    result.tenantId(), result.context(), result.database(), result.status().json(), result.changesets(),
                    result.millis(), result.error());
        }
        return result;
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
