package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.migrate.MigrateProperties;

import tools.jackson.databind.json.JsonMapper;

/**
 * Migrate watch's own bookkeeping (P51, R8), with the directory and the migrator standing in: which record a watch acts
 * on while records arrive as it starts, and how it ends while a migration runs. The real runs are
 * {@code MigrateWatchIntegrationTest}'s.
 */
@DisplayName("TenantMigrationPlan")
class TenantMigrationPlanTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(10);

    private final TenantSchemaMigrator migrator = mock(TenantSchemaMigrator.class);
    private final TenantDirectory directory = mock(TenantDirectory.class);
    private final TenantMigrationReporter reporter = mock(TenantMigrationReporter.class);
    private final TenantMigrationPlan plan = new TenantMigrationPlan(migrator, directory,
            new TenancyProperties(true, "meds", null, null, null, null, null, null, null, null, null),
            new MigrateProperties("watch", "migrator_meds", "secret", 4, Duration.ofSeconds(1), Duration.ofSeconds(1)),
            reporter, null);
    /** Every record the plan migrated, in order. */
    private final List<TenantRecord> migrated = new CopyOnWriteArrayList<>();
    /** The plan's directory listener, once its watch registered it. */
    private final AtomicReference<Consumer<TenantRecord>> listener = new AtomicReference<>();
    private Thread watch;

    @BeforeEach
    void standIns() {
        when(directory.caughtUp()).thenReturn(true);
        doAnswer(call -> {
            listener.set(call.getArgument(0));
            return null;
        }).when(directory).onChange(any());
        when(migrator.migrateTenant(any())).thenAnswer(call -> succeeded(call.getArgument(0)));
    }

    @AfterEach
    void endWatch() throws InterruptedException {
        plan.close();
        if (watch != null) {
            assertThat(watch.join(WAIT)).as("the watch ended").isTrue();
        }
    }

    private static TenantRecord alpha(String database, String updatedAt) {
        return record("alpha", "active", database, updatedAt);
    }

    private static TenantRecord record(String slug, String status, String database, String updatedAt) {
        return TenantRecord.read(JSON, """
                {"id": "%s", "name": "%s", "status": "%s", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"meds": {"database": "%s", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "%s"}
                """.formatted(slug, slug, status, database, slug, updatedAt));
    }

    private MigrationResult succeeded(TenantRecord tenant) {
        migrated.add(tenant);
        return new MigrationResult(tenant.id(), "meds", "meds", MigrationResult.Status.SUCCEEDED, null,
                Instant.parse("2026-12-09T09:00:00Z"), tenant.placementFor("meds").orElseThrow().database(), 0, 1);
    }

    private void startWatch() {
        watch = Thread.ofPlatform().name("migrate-watch-test").start(() -> {
            try {
                plan.watch();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Test
    @DisplayName("a record that arrives just after the watch read the directory is not undone by the older record read")
    void aRecordArrivingAsTheWatchStartsIsNotUndone() {
        TenantRecord deployed = alpha("shared-1", "2026-12-08T09:00:00Z");
        TenantRecord moved = alpha("own-1", "2026-12-09T09:00:00Z");
        when(directory.all()).thenReturn(List.of(deployed)).thenAnswer(call -> {
            // The watch has its copy of the directory; the moved record arrives now, on the source's thread.
            Thread source = Thread.ofPlatform().name("tenant-source-test").start(() -> listener.get().accept(moved));
            source.join(Duration.ofMillis(500));
            return List.of(deployed);
        });
        assertThat(plan.deploy()).isZero();

        startWatch();

        await().atMost(WAIT).untilAsserted(() -> assertThat(migrated).hasSize(2));
        await().during(Duration.ofMillis(500)).atMost(WAIT).untilAsserted(() ->
                assertThat(migrated).as("deploy's record, then the moved one only").containsExactly(deployed, moved));
    }

    @Test
    @DisplayName("close waits for a running migration, which runs to its end uninterrupted and is reported, then the watch ends")
    void closeWaitsForARunningMigration() throws Exception {
        TenantRecord epsilon = record("epsilon", "provisioning", "shared-1", "2026-12-09T09:00:00Z");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        when(migrator.migrateTenant(epsilon)).thenAnswer(call -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
            return succeeded(epsilon);
        });
        when(directory.all()).thenReturn(List.of());
        assertThat(plan.deploy()).isZero();
        startWatch();
        await().atMost(WAIT).until(() -> listener.get() != null);
        listener.get().accept(epsilon);
        assertThat(entered.await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("the migration started").isTrue();

        Thread closing = Thread.ofPlatform().name("context-close-test").start(plan::close);
        assertThat(closing.join(Duration.ofMillis(500))).as("close returned while the migration ran").isFalse();
        release.countDown();

        assertThat(closing.join(WAIT)).as("close returned once the migration ended").isTrue();
        assertThat(interrupted).as("the migration was interrupted").isFalse();
        verify(reporter).report(any());
        assertThat(watch.join(WAIT)).as("the watch ended").isTrue();
    }
}
