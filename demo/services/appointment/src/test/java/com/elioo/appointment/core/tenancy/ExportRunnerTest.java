package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import com.elioo.appointment.core.migrate.MigrateProperties;

/**
 * The export run mode (P51, R21): {@code --elioo.export=<slug> [--elioo.export.out=<dest>]} exports the tenant's schema
 * of this service's context with a fresh UUIDv7 command id, then exits 0; 1 when the export failed or the tenant has no
 * placement here; 2 on a usage error (a bad slug, no destination, no placements: tenancy off or {@code isolation=rls}).
 */
@DisplayName("ExportRunner")
class ExportRunnerTest {

    private static final String CONTEXT = "meds";
    private static final MigrateProperties MIGRATE = new MigrateProperties("", "migrator_meds", "secret", 4,
            Duration.ofMinutes(1), Duration.ofMillis(300));

    private final List<Integer> exits = new CopyOnWriteArrayList<>();
    private final TenantExporter exporter = mock(TenantExporter.class);
    private final TenantDirectory directory = new TenantDirectory();

    private static MockEnvironment environment(String slug, String destination, String out) {
        MockEnvironment environment = new MockEnvironment().withProperty("elioo.export", slug)
                .withProperty("elioo.export.destination", destination);
        if (out != null) {
            environment.setProperty("elioo.export.out", out);
        }
        return environment;
    }

    private void run(MockEnvironment environment, TenantExporter withExporter) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.refresh();
        new ExportRunner(environment, MIGRATE, withExporter, withExporter == null ? null : directory, context, exits::add)
                .run(new DefaultApplicationArguments());
    }

    private void place(String slug, String context) {
        directory.apply(slug, """
                {"id": "%s", "name": "%s", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []}, "hosts": [],
                 "placements": {"%s": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": true, "graceDays": 90, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(slug, slug, context, slug.replace('-', '_')));
        directory.markCaughtUp();
    }

    @Test
    @DisplayName("exported: exit 0, a UUIDv7 command id, --elioo.export.out over elioo.export.destination")
    void exportedExits0() {
        place("alpha", CONTEXT);
        when(exporter.context()).thenReturn(CONTEXT);
        when(exporter.export(eq("alpha"), any(UUID.class), any(ExportDestination.class)))
                .thenReturn(new TenantExporter.Exported("file:/out/alpha/x/meds-meds.zip", "0".repeat(64), 10));

        run(environment("alpha", "file:/destination", "file:/out"), exporter);

        assertThat(exits).containsExactly(0);
        ArgumentCaptor<UUID> command = ArgumentCaptor.forClass(UUID.class);
        ArgumentCaptor<ExportDestination> to = ArgumentCaptor.forClass(ExportDestination.class);
        verify(exporter).export(eq("alpha"), command.capture(), to.capture());
        assertThat(command.getValue().version()).isEqualTo(7);
        assertThat(to.getValue().location("k.zip")).isEqualTo("file:/out/k.zip");
    }

    @Test
    @DisplayName("without --elioo.export.out the export goes to elioo.export.destination")
    void destinationByDefault() {
        place("alpha", CONTEXT);
        when(exporter.context()).thenReturn(CONTEXT);
        when(exporter.export(eq("alpha"), any(UUID.class), any(ExportDestination.class)))
                .thenReturn(new TenantExporter.Exported("s3://exports/alpha/x/meds-meds.zip", "0".repeat(64), 10));

        run(environment("alpha", "s3://exports/tenants", null), exporter);

        assertThat(exits).containsExactly(0);
        ArgumentCaptor<ExportDestination> to = ArgumentCaptor.forClass(ExportDestination.class);
        verify(exporter).export(eq("alpha"), any(UUID.class), to.capture());
        assertThat(to.getValue().location("k.zip")).isEqualTo("s3://exports/tenants/k.zip");
    }

    @Test
    @DisplayName("an export that failed exits 1")
    void failedExits1() {
        place("alpha", CONTEXT);
        when(exporter.context()).thenReturn(CONTEXT);
        when(exporter.export(eq("alpha"), any(UUID.class), any(ExportDestination.class)))
                .thenThrow(new IllegalStateException("exists"));

        run(environment("alpha", "file:/destination", null), exporter);

        assertThat(exits).containsExactly(1);
    }

    @Test
    @DisplayName("a tenant with no placement for this context, or none known, exits 1 without exporting")
    void notPlacedHereExits1() {
        place("beta", "elsewhere");
        when(exporter.context()).thenReturn(CONTEXT);

        run(environment("beta", "file:/destination", null), exporter);
        run(environment("zeta", "file:/destination", null), exporter);

        assertThat(exits).containsExactly(1, 1);
        verify(exporter, never()).export(any(), any(), any());
    }

    @Test
    @DisplayName("a directory that does not catch up within elioo.migrate.directory-timeout exits 1")
    void directoryNotCaughtUpExits1() {
        when(exporter.context()).thenReturn(CONTEXT);

        run(environment("alpha", "file:/destination", null), exporter);

        assertThat(exits).containsExactly(1);
        verify(exporter, never()).export(any(), any(), any());
    }

    @Test
    @DisplayName("usage errors exit 2: a bad slug, no destination, a destination of another form, no placements (rls)")
    void usageErrorsExit2() {
        place("alpha", CONTEXT);
        when(exporter.context()).thenReturn(CONTEXT);

        for (Map.Entry<String, String> bad : Map.of("Alpha", "file:/destination", "alpha", " ").entrySet()) {
            run(environment(bad.getKey(), bad.getValue(), null), exporter);
        }
        run(environment("alpha", "", "ftp://elsewhere"), exporter);
        // isolation=rls, or tenancy off: no exporter, so no placement to read.
        run(environment("alpha", "file:/destination", null), null);

        assertThat(exits).containsExactly(2, 2, 2, 2);
        verify(exporter, never()).export(any(), any(), any());
    }
}
