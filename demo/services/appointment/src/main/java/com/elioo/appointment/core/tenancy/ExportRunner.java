package com.elioo.appointment.core.tenancy;

import java.util.Objects;
import java.util.UUID;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.util.Ids;

import lombok.extern.slf4j.Slf4j;

/**
 * The tenant export run mode (P51, R21; plan 2 I3): {@code java -jar app.jar --elioo.export=<slug>
 * [--elioo.export.out=<file:/dir|s3://bucket/prefix>]} exports the tenant's schema of this service's context
 * ({@link TenantExporter}) under a fresh UUIDv7 command id to {@code --elioo.export.out}, else
 * {@code elioo.export.destination}, closes the context and exits:
 * <ul>
 *   <li>0: exported; one INFO line {@code Exported: tenant=<slug>, context=<c>, commandId=<id>, location=<where>,
 *       bytes=<n>, ms=<n>};</li>
 *   <li>1: the export failed (ERROR, the error's class), the tenant has no placement in this context, or the tenant
 *       directory did not catch up within {@code elioo.migrate.directory-timeout};</li>
 *   <li>2: a usage error: a value that is no slug, no destination or one of neither form, or no placements to read
 *       (tenancy off, or {@code elioo.tenancy.isolation=rls}: identity-only tenancy keeps one schema, R20).</li>
 * </ul>
 * The run is a migrate-like run ({@code MigrateModeEnvironment}): no web server, no messaging, beans made lazily. The
 * exit closes the context ({@link SpringApplication#exit}), then hands the code to {@code exit}: {@code System::exit} in
 * the service, a recorder in a test.
 */
@Slf4j
public final class ExportRunner implements ApplicationRunner {

    /** The exit code of an export that failed. */
    static final int FAILED = 1;
    /** The exit code of a usage error. */
    static final int USAGE = 2;

    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    private static final long DIRECTORY_POLL_MILLIS = 50;

    private final Environment environment;
    private final MigrateProperties migrate;
    private final TenantExporter exporter;
    private final TenantDirectory directory;
    private final ConfigurableApplicationContext context;
    private final IntConsumer exit;

    /**
     * @param exporter  the exporter; null without placements (tenancy off, or {@code isolation=rls})
     * @param directory the tenant directory; null when tenancy is off
     */
    public ExportRunner(Environment environment, MigrateProperties migrate, TenantExporter exporter,
            TenantDirectory directory, ConfigurableApplicationContext context, IntConsumer exit) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.migrate = Objects.requireNonNull(migrate, "migrate");
        this.exporter = exporter;
        this.directory = directory;
        this.context = Objects.requireNonNull(context, "context");
        this.exit = Objects.requireNonNull(exit, "exit");
    }

    @Override
    public void run(ApplicationArguments args) {
        String tenantId = environment.getProperty("elioo.export", "").trim();
        if (tenantId.isEmpty()) {
            return;
        }
        exitWith(export(tenantId));
    }

    private int export(String tenantId) {
        if (!SLUG.matcher(tenantId).matches()) {
            log.error("elioo.export must be a tenant slug: [a-z][a-z0-9-]{1,30}");
            return USAGE;
        }
        if (exporter == null || directory == null) {
            log.error("elioo.export needs tenancy with isolation=schema: no tenant placements to export");
            return USAGE;
        }
        String out = environment.getProperty("elioo.export.out", "");
        String value = out.isBlank() ? environment.getProperty("elioo.export.destination", "") : out;
        ExportDestination to;
        try {
            to = ExportDestination.parse(value, environment.getProperty("elioo.export.s3-endpoint"),
                    environment.getProperty("elioo.export.s3-region"));
        } catch (IllegalArgumentException e) {
            log.error("elioo.export needs a destination: --elioo.export.out or elioo.export.destination, file:/dir or"
                    + " s3://bucket/prefix");
            return USAGE;
        }
        try (to) {
            return export(tenantId, to);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Export interrupted: tenant={}", tenantId);
            return FAILED;
        }
    }

    private int export(String tenantId, ExportDestination to) throws InterruptedException {
        long start = System.nanoTime();
        if (!awaitDirectory()) {
            log.error("Export: tenant directory not caught up, timeoutMs={}", migrate.directoryTimeout().toMillis());
            return FAILED;
        }
        String context = exporter.context();
        if (TenantExporter.placement(directory, tenantId, context).isEmpty()) {
            log.error("Export: the tenant has no placement in this context, tenant={}, context={}", tenantId, context);
            return FAILED;
        }
        UUID commandId = Ids.newId();
        try {
            TenantExporter.Exported exported = exporter.export(tenantId, commandId, to);
            log.info("Exported: tenant={}, context={}, commandId={}, location={}, bytes={}, ms={}", tenantId, context,
                    commandId, exported.location(), exported.bytes(), millisSince(start));
            return 0;
        } catch (RuntimeException e) {
            log.error("Export failed: tenant={}, context={}, commandId={}, error={}", tenantId, context, commandId,
                    TenantExporter.errorOf(e));
            return FAILED;
        }
    }

    private boolean awaitDirectory() throws InterruptedException {
        long deadline = System.nanoTime() + migrate.directoryTimeout().toNanos();
        while (!directory.caughtUp()) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            Thread.sleep(DIRECTORY_POLL_MILLIS);
        }
        return true;
    }

    private void exitWith(int code) {
        exit.accept(SpringApplication.exit(context, () -> code));
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
