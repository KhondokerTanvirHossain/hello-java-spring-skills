package com.elioo.appointment.core.tenancy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.elioo.appointment.core.migrate.MigrateMode;
import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.migrate.MigrationPlan;

import lombok.extern.slf4j.Slf4j;

/**
 * The migrate plan of a service with tenancy (P51, R7, R8, R19, R22). {@link #deploy}:
 * <ol>
 *   <li>waits for the tenant directory to catch up, at most {@code elioo.migrate.directory-timeout}; past it the run
 *       fails (1) before any database is touched;</li>
 *   <li>applies {@code ref/} and {@code platform/} to every database alias, each followed by the steps'
 *       {@code afterDatabase} ({@link TenantSchemaMigrator#migrateShared});</li>
 *   <li>applies {@code tenant/} to the schema of every tenant the directory places in this context and has not removed,
 *       at most {@code elioo.migrate.parallelism} at once (a virtual thread per schema behind a semaphore). A tenant on a
 *       database whose shared changelogs failed is not attempted, and fails with that database's error. Each schema's
 *       result, its steps' {@code afterTenantSchema} already run, is reported on {@code platform.tenant-migration.v1}
 *       ({@link TenantMigrationReporter}); once one report failed, the run fails (1) and reports no more.</li>
 * </ol>
 * One INFO line per database, {@code Migrated: database=<alias>, status=<succeeded|failed>, changesets=<n>, ms=<n>},
 * one per tenant schema, {@code Migrated: tenant=<slug>, context=<c>, database=<alias>, status=<succeeded|failed>,
 * changesets=<n>, ms=<n>}, a failed line ending in {@code , error=<class>}, then {@code Migrate deploy: schemas=<n>,
 * succeeded=<n>, failed=<n>, ms=<n>} over the tenant schemas. 0 when nothing failed, else 1.
 *
 * <p>{@link #watch}, after a deploy that returned 0, touches {@code elioo.migrate.ready-file} (the watch's health check;
 * a deploy in watch mode removes a stale one first), then stays up until {@link #close}. It migrates a tenant when its
 * record arrives as {@code provisioning}, or when its placement for this context differs from the last one this process
 * saw (R8); a removed tenant, or one with no placement here, is never touched. A tenant's records are taken one at a
 * time, so no two migrations of one schema overlap, and records that pile up behind a running one collapse into the
 * newest; different tenants migrate side by side, at most {@code parallelism} at once. Each result is logged and
 * reported as in deploy; a report that failed is tried again every 10 s until it lands or the watch ends. As the context
 * closes, {@link #close} waits for the watch to end: the watch starts no new migration, lets the running ones end and
 * their reports go out (at most 30 s; a migration cut short there can leave its schema's changelog lock held), then
 * removes the ready file. The reports' producer closes after the plan. Once a watch watches, it starts the export
 * commands' listener ({@link TenantCommandListener}, R21), which the context stops before it closes the plan.
 */
@Slf4j
public final class TenantMigrationPlan implements MigrationPlan, AutoCloseable {

    private static final long DIRECTORY_POLL_MILLIS = 50;
    private static final long REPORT_RETRY_MILLIS = 10_000;
    private static final long STOP_WAIT_SECONDS = 30;
    /** How long {@link #close} waits for the watch to end: the running migrations' time, and a little for the rest. */
    private static final long CLOSE_WAIT_SECONDS = STOP_WAIT_SECONDS + 5;

    private final TenantSchemaMigrator migrator;
    private final TenantDirectory directory;
    private final TenancyProperties tenancy;
    private final MigrateProperties migrate;
    private final Consumer<MigrationResult> report;
    private final Path readyFile;
    private final Runnable onWatching;

    /** The record this process last acted on, per tenant: deploy's view of the directory, then each record watched. */
    private final Map<String, TenantRecord> seen = new ConcurrentHashMap<>();
    /** The newest record due for migration, per tenant, not yet taken. */
    private final Map<String, TenantRecord> pending = new ConcurrentHashMap<>();
    /** The tenants whose records a worker is taking. */
    private final Set<String> draining = ConcurrentHashMap.newKeySet();
    private final CountDownLatch stop = new CountDownLatch(1);
    private final CountDownLatch ended = new CountDownLatch(1);
    private final AtomicBoolean watching = new AtomicBoolean();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private volatile Semaphore watchPermits;
    private volatile ExecutorService workers;

    /**
     * A plan that reports nothing and has no ready file: the kit's own tests deploy their databases with it, where no
     * registry listens.
     */
    public TenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory, TenancyProperties tenancy,
            MigrateProperties migrate) {
        this(migrator, directory, tenancy, migrate, result -> {
        }, null, () -> {
        });
    }

    /**
     * @param reporter  publishes each schema's result
     * @param readyFile touched once a watch's deploy phase succeeded ({@code elioo.migrate.ready-file}); null for none
     */
    public TenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory, TenancyProperties tenancy,
            MigrateProperties migrate, TenantMigrationReporter reporter, Path readyFile) {
        this(migrator, directory, tenancy, migrate, reporter, readyFile, () -> {
        });
    }

    /**
     * @param onWatching run once a watch watches, its ready file touched: it starts the watch's
     *                   {@link TenantCommandListener}
     */
    public TenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory, TenancyProperties tenancy,
            MigrateProperties migrate, TenantMigrationReporter reporter, Path readyFile, Runnable onWatching) {
        this(migrator, directory, tenancy, migrate, Objects.requireNonNull(reporter, "reporter")::report, readyFile,
                onWatching);
    }

    private TenantMigrationPlan(TenantSchemaMigrator migrator, TenantDirectory directory, TenancyProperties tenancy,
            MigrateProperties migrate, Consumer<MigrationResult> report, Path readyFile, Runnable onWatching) {
        this.migrator = Objects.requireNonNull(migrator, "migrator");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.tenancy = Objects.requireNonNull(tenancy, "tenancy");
        this.migrate = Objects.requireNonNull(migrate, "migrate");
        this.report = report;
        this.readyFile = readyFile;
        this.onWatching = Objects.requireNonNull(onWatching, "onWatching");
    }

    @Override
    public int deploy() {
        long start = System.nanoTime();
        if (migrate.migrateMode().filter(MigrateMode.WATCH::equals).isPresent()) {
            removeReadyFile();
        }
        try {
            if (!awaitDirectory(migrate.directoryTimeout())) {
                log.error("Migrate deploy: tenant directory not caught up, timeoutMs={}",
                        migrate.directoryTimeout().toMillis());
                return 1;
            }
            Map<String, String> failedDatabases = migrateDatabases();
            AtomicBoolean reportFailed = new AtomicBoolean();
            List<MigrationResult> results = migrateTenants(failedDatabases, reportFailed);
            long failed = results.stream().filter(result -> result.status() == MigrationResult.Status.FAILED).count();
            log.info("Migrate deploy: schemas={}, succeeded={}, failed={}, ms={}", results.size(), results.size() - failed,
                    failed, millisSince(start));
            return failed == 0 && failedDatabases.isEmpty() && !reportFailed.get() ? 0 : 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Migrate deploy: interrupted, ms={}", millisSince(start));
            return 1;
        }
    }

    @Override
    public boolean watches() {
        return true;
    }

    /**
     * Watches the directory until {@link #close}: first the records that changed since deploy read the directory, then
     * every record the directory takes. Touches the ready file once it watches. As it ends it starts no new migration,
     * waits for the running ones and their reports (at most 30 s; past that they are interrupted), and removes the ready
     * file.
     */
    @Override
    public void watch() throws InterruptedException {
        watching.set(true);
        watchPermits = new Semaphore(migrate.parallelism());
        workers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("elioo-migrate-watch-", 0).factory());
        try {
            directory.onChange(record -> taken(record, false));
            // A record the source takes meanwhile waits for this copy to be gone through: an older record of the copy
            // never undoes a newer one taken.
            synchronized (this) {
                for (TenantRecord record : directory.all()) {
                    taken(record, true);
                }
            }
            touchReadyFile();
            log.info("Migrate watch: watching for new tenants, context={}", tenancy.context());
            onWatching.run();
            stop.await();
        } finally {
            stopping.set(true);
            workers.shutdown();
            if (!workers.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Migrate watch: a migration was still running as the watch ended");
                workers.shutdownNow();
            }
            removeReadyFile();
            ended.countDown();
        }
    }

    /**
     * Ends {@link #watch}, and waits for it to end (at most 35 s): the context closes the plan before the reporter it
     * depends on, so the running migrations' reports still go out.
     */
    @Override
    public void close() {
        stop.countDown();
        if (!watching.get()) {
            return;
        }
        try {
            if (!ended.await(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Migrate watch: still ending as the context closed");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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

    /**
     * Every placed tenant not removed, by slug, {@code parallelism} at once; each result logged as it ends, then reported
     * unless a report failed already. Deploy's view of the directory is what a watch compares its records with.
     */
    private List<MigrationResult> migrateTenants(Map<String, String> failedDatabases, AtomicBoolean reportFailed)
            throws InterruptedException {
        String context = tenancy.context();
        List<TenantRecord> known = List.copyOf(directory.all());
        known.forEach(record -> seen.put(record.id(), record));
        List<TenantRecord> tenants = known.stream()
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
                    MigrationResult result;
                    permits.acquireUninterruptibly();
                    try {
                        result = logged(migrateOne(tenant, failedDatabases));
                    } finally {
                        permits.release();
                    }
                    if (!reportFailed.get() && !reported(result)) {
                        reportFailed.set(true);
                    }
                    return result;
                }));
            }
            List<MigrationResult> results = new ArrayList<>();
            for (Future<MigrationResult> result : running) {
                results.add(result.get());
            }
            return results;
        } catch (ExecutionException e) {
            // migrateTenant never throws, nor does a report; only an Error gets here.
            throw new IllegalStateException("A schema's migration did not end", e.getCause());
        }
    }

    private MigrationResult migrateOne(TenantRecord tenant, Map<String, String> failedDatabases) {
        String alias = tenant.placementFor(tenancy.context()).map(TenantRecord.Placement::database).orElse(null);
        String databaseError = alias == null ? null : failedDatabases.get(alias);
        return databaseError == null ? migrator.migrateTenant(tenant) : migrator.notMigrated(tenant, alias, databaseError);
    }

    /** Reports the result once; false, with one WARN naming the error's class, when the report failed. */
    private boolean reported(MigrationResult result) {
        try {
            report.accept(result);
            return true;
        } catch (TenantMigrationReporter.ReportFailedException e) {
            log.warn("Migration report failed: tenant={}, error={}", result.tenantId(), TenantSchemaMigrator.errorOf(
                    e.getCause() == null ? e : e.getCause()));
            return false;
        }
    }

    // --- watch -----------------------------------------------------------------------------------

    /**
     * A record the directory took ({@code reconciling}: one deploy may have missed, read as the watch starts). It is due
     * (R8) when it arrives as {@code provisioning}, or when its placement for this context differs from the one this
     * process last saw; never when removed or not placed here. While reconciling, the very record deploy read is not
     * due again. Called by the directory's source thread and by the watch's start, one record at a time; once the watch
     * ends, no record is due.
     */
    private synchronized void taken(TenantRecord record, boolean reconciling) {
        if (stopping.get()) {
            return;
        }
        TenantRecord previous = seen.put(record.id(), record);
        if (reconciling && record.equals(previous)) {
            return;
        }
        TenantRecord.Placement placement = record.placementFor(tenancy.context()).orElse(null);
        if (record.status() == TenantStatus.REMOVED || placement == null) {
            return;
        }
        TenantRecord.Placement before = previous == null ? null : previous.placementFor(tenancy.context()).orElse(null);
        if (record.status() != TenantStatus.PROVISIONING && placement.equals(before)) {
            return;
        }
        pending.put(record.id(), record);
        if (draining.add(record.id())) {
            try {
                workers.execute(() -> drain(record.id()));
            } catch (RejectedExecutionException ending) {
                draining.remove(record.id());
            }
        }
    }

    /** Takes the tenant's pending records one after another until none is left, or the watch ends. */
    private void drain(String tenantId) {
        while (!Thread.currentThread().isInterrupted() && !stopping.get()) {
            TenantRecord next = pending.remove(tenantId);
            if (next == null) {
                draining.remove(tenantId);
                // A record that arrived between the two lines above found the tenant still draining: take it here.
                if (!pending.containsKey(tenantId) || !draining.add(tenantId)) {
                    return;
                }
                continue;
            }
            try {
                migrateWatched(next);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        draining.remove(tenantId);
    }

    /**
     * One schema: migrated (its steps run), logged, then reported, the report tried again every 10 s until it lands or
     * the watch ends. Not started once the watch ends.
     */
    private void migrateWatched(TenantRecord tenant) throws InterruptedException {
        MigrationResult result;
        watchPermits.acquire();
        try {
            if (stopping.get()) {
                return;
            }
            result = logged(migrator.migrateTenant(tenant));
        } finally {
            watchPermits.release();
        }
        while (!reported(result)) {
            if (stop.await(REPORT_RETRY_MILLIS, TimeUnit.MILLISECONDS)) {
                log.warn("Migrate watch: result not reported as the watch ended, tenant={}", result.tenantId());
                return;
            }
        }
    }

    private void touchReadyFile() {
        if (readyFile == null) {
            return;
        }
        try {
            if (!Files.exists(readyFile)) {
                Files.createFile(readyFile);
            }
        } catch (IOException e) {
            log.error("Migrate watch: ready file not written, error={}", e.getClass().getSimpleName());
        }
    }

    private void removeReadyFile() {
        if (readyFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(readyFile);
        } catch (IOException e) {
            log.warn("Migrate watch: ready file not removed, error={}", e.getClass().getSimpleName());
        }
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
