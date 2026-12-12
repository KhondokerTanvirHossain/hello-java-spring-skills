package com.elioo.analytics.integration.appointmentsperdoctorday;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The scheduled jobs on the real scheduler (P52): a refresh held inside the database must neither stop the gauge poll
 * nor run past its timeout. The class runs its own context (refresh every second, timeout 6 seconds, poll every
 * second), closed afterwards so no later test sees a refresh running behind it. The job waits for its run on a scheduler
 * thread, so this is also the proof that the poll has a thread of its own (two scheduler threads, fixed-rate poll).
 */
@DirtiesContext
@TestPropertySource(properties = {
        "elioo.analytics.refresh-interval=PT1S",
        "elioo.analytics.refresh-timeout-seconds=6",
        "elioo.analytics.raw-lag-interval=PT1S"})
@DisplayName("Analytics scheduling")
class AnalyticsSchedulingIntegrationTest extends AbstractAnalyticsIntegrationTest {

    private static final String FAILURES = "elioo.analytics.report.refresh.failures";
    private static final Duration PATIENCE = Duration.ofSeconds(3);

    @Autowired
    private MeterRegistry meters;

    /** The refresh's last statement moves the watermark; the trigger holds it there far longer than the timeout. */
    @BeforeEach
    void holdTheNextRefresh() throws SQLException {
        try (Connection migrator = connectAs("migrator_analytics"); Statement ddl = migrator.createStatement()) {
            ddl.execute("""
                    CREATE FUNCTION report.hold_state() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN PERFORM pg_sleep(30); RETURN NEW; END $$""");
            ddl.execute("CREATE TRIGGER hold_state BEFORE INSERT OR UPDATE ON report.refresh_state "
                    + "FOR EACH ROW EXECUTE FUNCTION report.hold_state()");
        }
        raw.appointment(UUID.randomUUID(), DOCTOR_A, "CONFIRMED", DEC_10_9AM);
    }

    @AfterEach
    void releaseTheHold() throws SQLException {
        // A cancelled run's connection stays busy in the sleep until the server ends it: end it, or the DDL below waits for it.
        testData.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE wait_event = 'PgSleep'")
                .fetch().all().collectList().block();
        try (Connection migrator = connectAs("migrator_analytics"); Statement ddl = migrator.createStatement()) {
            ddl.execute("DROP TRIGGER hold_state ON report.refresh_state");
            ddl.execute("DROP FUNCTION report.hold_state()");
        }
    }

    @Test
    @DisplayName("the gauge poll updates while a refresh is held in the database")
    void pollRunsWhileARefreshIsHeld() throws InterruptedException {
        assertThat(waitFor(this::refreshIsHeld, Duration.ofSeconds(10))).as("a refresh is held").isTrue();

        raw.heartbeat("main", Instant.now().minusSeconds(500));

        assertThat(waitFor(() -> lag() >= 500.0, PATIENCE)).as("the poll saw the new heartbeat while the refresh was held")
                .isTrue();
        assertThat(refreshIsHeld()).as("the refresh was still held").isTrue();
    }

    @Test
    @DisplayName("a refresh held longer than the timeout ends as a failed run")
    void heldRefreshEndsAtTheTimeout() throws InterruptedException {
        // Counted from a run held in this test: the job starts a run only once the last one ended and was counted, so
        // a run the other test's teardown ended is in the count already, and the only end of this one within the
        // wait (the hold is 30 seconds) is the timeout.
        assertThat(waitFor(this::refreshIsHeld, Duration.ofSeconds(10))).as("a refresh is held").isTrue();
        double before = failures();

        assertThat(waitFor(() -> failures() > before, Duration.ofSeconds(15))).as("the held run failed").isTrue();
    }

    private boolean refreshIsHeld() {
        Long sleeping = testData.sql("SELECT count(*) AS n FROM pg_stat_activity WHERE wait_event = 'PgSleep'")
                .map(row -> row.get("n", Long.class)).one().block();
        return sleeping != null && sleeping > 0;
    }

    private double lag() {
        var gauge = meters.find("elioo.analytics.raw.lag").tag("database", "main").gauge();
        return gauge == null ? 0 : gauge.value();
    }

    private double failures() {
        var counter = meters.find(FAILURES).tag("report", "appointments-per-doctor-day").counter();
        return counter == null ? 0 : counter.count();
    }

    private static boolean waitFor(BooleanSupplier condition, Duration patience) throws InterruptedException {
        long deadline = System.nanoTime() + patience.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }
}
