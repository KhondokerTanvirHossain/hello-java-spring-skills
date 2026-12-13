package com.elioo.audit.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.StreamResult;
import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.digest.DigestSigner;
import com.elioo.audit.digest.FileDigestDestination;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * The retention run mode against the real schema (GUIDE §17): {@link PartitionMaintenance} on the owner's
 * DataSource with a fixed clock, rows appended through {@link AuditEventStore} as the runtime user, the chain
 * checked by {@link ChainVerifier} after a drop; and the run mode itself through the real entry point.
 *
 * <p>The database is shared with every other integration test, so these tests use months of 2019 to 2021
 * only (far behind the partitions the migration made) and drop each partition of those years afterwards.
 */
@DisplayName("The retention run mode")
class RetentionIntegrationTest {

    private static final String STREAM = "appointment.audit.v1:0";
    private static final String OTHER = "appointment.audit.v1:1";
    private static final String AUDIT_EVENT = "audit.audit_event";
    private static final String ACTIVITY_RECORD = "audit.activity_record";
    /** The years these tests make partitions in; cleared after each test. */
    private static final String TEST_YEARS = "_y20(19|20|21)m";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] KEY = AuditDatabase.DIGEST_KEY.getBytes(StandardCharsets.UTF_8);

    private static final DataSource OWNER = new DriverManagerDataSource(AuditDatabase.POSTGRES.getJdbcUrl(),
            AuditDatabase.OWNER, AuditDatabase.OWNER_PASSWORD);

    /** The runtime user's DataSource; a test can make it run a step just before a verify opens its stream's transaction. */
    private static final HookedDataSource RUNTIME = new HookedDataSource(new DriverManagerDataSource(
            AuditDatabase.POSTGRES.getJdbcUrl(), AuditDatabase.RUNTIME, AuditDatabase.RUNTIME_PASSWORD));

    private static Path digests;
    private static AnnotationConfigApplicationContext context;
    private static AuditEventStore store;
    private static ChainVerifier verifier;

    @BeforeAll
    static void startContext() throws IOException {
        digests = Files.createTempDirectory("audit-retention-digests");
        context = new AnnotationConfigApplicationContext(RuntimeContext.class);
        store = context.getBean(AuditEventStore.class);
        verifier = context.getBean(ChainVerifier.class);
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @BeforeEach
    @AfterEach
    void clear() throws SQLException, IOException {
        try (Stream<Path> files = Files.list(digests)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            for (String partition : partitionsOf(AUDIT_EVENT)) {
                if (partition.matches(".*" + TEST_YEARS + ".*")) {
                    statement.executeUpdate("DROP TABLE " + partition);
                }
            }
            for (String partition : partitionsOf(ACTIVITY_RECORD)) {
                if (partition.matches(".*" + TEST_YEARS + ".*")) {
                    statement.executeUpdate("DROP TABLE " + partition);
                }
            }
            statement.executeUpdate("TRUNCATE audit.audit_event, audit.activity_record, audit.audit_dedupe,"
                    + " audit.audit_quarantine, audit.stream_head, audit.chain_anchor");
        }
    }

    @Test
    @DisplayName("it makes the current month's partition and partitionsAhead more, on both tables")
    void createsPartitionsAhead() throws SQLException {
        maintenance("2021-02-10", Period.ofYears(7), Period.ofDays(180)).ensureAhead(LocalDate.parse("2021-02-10"));

        assertThat(partitionsOf(AUDIT_EVENT)).contains("audit.audit_event_y2021m02", "audit.audit_event_y2021m03",
                        "audit.audit_event_y2021m04", "audit.audit_event_y2021m05")
                .doesNotContain("audit.audit_event_y2021m01", "audit.audit_event_y2021m06");
        assertThat(partitionsOf(ACTIVITY_RECORD)).contains("audit.activity_record_y2021m02",
                        "audit.activity_record_y2021m05")
                .doesNotContain("audit.activity_record_y2021m06");
    }

    @Test
    @DisplayName("making partitions behind a long reader waits at most the lock timeout, then fails, as a drop does")
    void ensureAheadGivesUpBehindALongReader() throws Exception {
        try (Connection reader = AuditDatabase.asOwner()) {
            reader.setAutoCommit(false);
            execute(reader, "LOCK TABLE audit.audit_event IN ACCESS SHARE MODE");
            try {
                CompletableFuture<Void> ensure = CompletableFuture.runAsync(() ->
                        maintenance("2021-02-10", Period.ofYears(7), Period.ofDays(180))
                                .ensureAhead(LocalDate.parse("2021-02-10")));

                assertThatThrownBy(() -> ensure.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOf(DataAccessException.class);
            } finally {
                reader.rollback();
            }
        }
        assertThat(partitionsOf(AUDIT_EVENT)).doesNotContain("audit.audit_event_y2021m02");
    }

    @Test
    @DisplayName("a month whose rows wait in the default partition gets its partition, and the rows move into it")
    void createsMonthHoldingRowsInDefault() throws SQLException {
        append(STREAM, Instant.parse("2021-08-15T10:00:00Z"));
        insertActivity(Instant.parse("2021-09-15T10:00:00Z"));
        assertThat(tablesHolding(AUDIT_EVENT)).containsExactly("audit.audit_event_default");

        maintenance("2021-07-01", Period.ofYears(7), Period.ofDays(180)).ensureAhead(LocalDate.parse("2021-07-01"));

        assertThat(tablesHolding(AUDIT_EVENT)).containsExactly("audit.audit_event_y2021m08");
        assertThat(tablesHolding(ACTIVITY_RECORD)).containsExactly("audit.activity_record_y2021m09");
    }

    @Test
    @DisplayName("an audit partition past retention is dropped (14 months old, 1y), one 11 months old is kept")
    void dropsExpiredAuditPartition() throws SQLException {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 4));
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 7));
        append(STREAM, Instant.parse("2019-04-10T08:00:00Z"));
        append(STREAM, Instant.parse("2019-04-20T08:00:00Z"));
        append(STREAM, Instant.parse("2019-07-05T08:00:00Z"));

        List<String> dropped = maintenance("2020-06-15", Period.ofYears(1), Period.ofDays(180))
                .dropExpired(LocalDate.parse("2020-06-15"));

        assertThat(dropped).containsExactly("audit.audit_event_y2019m04");
        assertThat(partitionsOf(AUDIT_EVENT)).doesNotContain("audit.audit_event_y2019m04")
                .contains("audit.audit_event_y2019m07");
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream = '" + STREAM + "'")).isOne();
        assertThat(anchoredSeqs(STREAM)).as("seq 2: its successor is in July").containsExactly(2L);
    }

    @Test
    @DisplayName("an activity partition past its retention (180d) is dropped, with no anchor; a newer one is kept")
    void dropsExpiredActivityPartition() throws SQLException {
        createMonth(ACTIVITY_RECORD, YearMonth.of(2019, 11));
        createMonth(ACTIVITY_RECORD, YearMonth.of(2020, 1));
        insertActivity(Instant.parse("2019-11-20T08:00:00Z"));
        insertActivity(Instant.parse("2020-01-20T08:00:00Z"));

        List<String> dropped = maintenance("2020-06-15", Period.ofYears(7), Period.ofDays(180))
                .dropExpired(LocalDate.parse("2020-06-15"));

        assertThat(dropped).containsExactly("audit.activity_record_y2019m11");
        assertThat(partitionsOf(ACTIVITY_RECORD)).doesNotContain("audit.activity_record_y2019m11")
                .contains("audit.activity_record_y2020m01");
        assertThat(count("SELECT count(*) FROM audit.activity_record")).isOne();
        assertThat(count("SELECT count(*) FROM audit.chain_anchor")).isZero();
    }

    @Test
    @DisplayName("the default partition is never dropped, whatever the rows in it")
    void neverDropsTheDefaultPartition() throws SQLException {
        append(STREAM, Instant.parse("2019-02-10T08:00:00Z"));
        insertActivity(Instant.parse("2019-02-10T08:00:00Z"));

        List<String> dropped = maintenance("2021-06-15", Period.ofYears(1), Period.ofDays(180))
                .dropExpired(LocalDate.parse("2021-06-15"));

        assertThat(dropped).isEmpty();
        assertThat(tablesHolding(AUDIT_EVENT)).containsExactly("audit.audit_event_default");
        assertThat(tablesHolding(ACTIVITY_RECORD)).containsExactly("audit.activity_record_default");
    }

    @Test
    @DisplayName("a stream spanning two months verifies through the anchor after the older is dropped;"
            + " so does a stream that lived only in the dropped month")
    void verificationSurvivesDropThroughAnchor() throws SQLException {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 4));
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 7));
        for (int day = 1; day <= 3; day++) {
            append(STREAM, Instant.parse("2019-04-0" + day + "T08:00:00Z"));
        }
        digestAt("2019-04-04T02:30:00Z");
        append(STREAM, Instant.parse("2019-07-01T08:00:00Z"));
        append(STREAM, Instant.parse("2019-07-02T08:00:00Z"));
        append(OTHER, Instant.parse("2019-04-05T08:00:00Z"));
        append(OTHER, Instant.parse("2019-04-06T08:00:00Z"));
        digestAt("2019-07-03T02:30:00Z");
        assertThat(verifier.verifyAll().intact()).as("before the drop").isTrue();

        maintenance("2020-06-15", Period.ofYears(1), Period.ofDays(180)).dropExpired(LocalDate.parse("2020-06-15"));

        assertThat(anchoredSeqs(STREAM)).containsExactly(3L);
        assertThat(anchoredSeqs(OTHER)).as("its last row, which stream_head names").containsExactly(2L);
        assertEveryGapAndHeadChainsThroughAnAnchor();
        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isTrue();
        assertThat(report.streams()).containsExactly(new StreamResult(STREAM, 2, null, null),
                new StreamResult(OTHER, 0, null, null));
    }

    @Test
    @DisplayName("a verify that waits on a drop's lock sees the drop and its anchors together: intact, no false MISSING_ROW")
    void verifyOverlappingADropStaysIntact() throws Exception {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 4));
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 7));
        for (int day = 1; day <= 3; day++) {
            append(STREAM, Instant.parse("2019-04-0" + day + "T08:00:00Z"));
        }
        append(STREAM, Instant.parse("2019-07-01T08:00:00Z"));
        append(STREAM, Instant.parse("2019-07-02T08:00:00Z"));

        try (Connection retention = AuditDatabase.asOwner()) {
            retention.setAutoCommit(false);
            // After verifyAll has listed the streams, before it opens the stream's transaction: the retention
            // run's transaction takes its lock on the parent, as PartitionMaintenance does.
            RUNTIME.beforeSecondConnection(() -> execute(retention, "LOCK TABLE audit.audit_event IN ACCESS EXCLUSIVE MODE"));
            CompletableFuture<VerificationReport> verify = CompletableFuture.supplyAsync(verifier::verifyAll);
            awaitRuntimeUserWaitingOnALock();

            execute(retention, """
                    INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at)
                    SELECT e.stream, e.seq, e.hash, now() FROM audit.audit_event_y2019m04 e
                    WHERE NOT EXISTS (SELECT 1 FROM audit.audit_event_y2019m04 n
                                      WHERE n.stream = e.stream AND n.seq = e.seq + 1)""");
            execute(retention, "DROP TABLE audit.audit_event_y2019m04");
            retention.commit();

            VerificationReport report = verify.get(30, TimeUnit.SECONDS);
            assertThat(report.streams()).containsExactly(new StreamResult(STREAM, 2, null, null));
            assertThat(report.intact()).isTrue();
        }
    }

    @Test
    @DisplayName("one stream straddling a month (a late row dated before newer ones), the older month dropped:"
            + " intact through anchors 3 and 5, and an owner edit of seq 7 is still reported at 7")
    void interleavedMonthsVerifyAfterDrop() throws SQLException {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 11));
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 12));
        append(STREAM, Instant.parse("2019-11-10T08:00:00Z"));
        append(STREAM, Instant.parse("2019-11-11T08:00:00Z"));
        append(STREAM, Instant.parse("2019-11-12T08:00:00Z"));
        digestAt("2019-11-13T02:30:00Z");
        append(STREAM, Instant.parse("2019-12-01T00:00:01Z"));
        append(STREAM, Instant.parse("2019-11-30T23:59:59Z"));
        append(STREAM, Instant.parse("2019-12-01T00:00:02Z"));
        append(STREAM, Instant.parse("2019-12-02T08:00:00Z"));
        append(STREAM, Instant.parse("2019-12-03T08:00:00Z"));
        digestAt("2019-12-04T02:30:00Z");

        List<String> dropped = maintenance("2020-12-15", Period.ofYears(1), Period.ofDays(180))
                .dropExpired(LocalDate.parse("2020-12-15"));

        assertThat(dropped).containsExactly("audit.audit_event_y2019m11");
        assertThat(anchoredSeqs(STREAM)).containsExactly(3L, 5L);
        assertThat(seqs(STREAM)).containsExactly(4L, 6L, 7L, 8L);
        assertEveryGapAndHeadChainsThroughAnAnchor();
        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isTrue();
        assertThat(report.streams()).containsExactly(new StreamResult(STREAM, 4, null, null));

        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            assertThat(statement.executeUpdate("UPDATE audit.audit_event SET actor = 'someone-else'"
                    + " WHERE stream = '" + STREAM + "' AND seq = 7")).isOne();
        }
        assertThat(verifier.verifyAll().streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.HASH_MISMATCH);
            assertThat(result.firstBrokenSeq()).isEqualTo(7L);
        });
    }

    @Test
    @DisplayName("audit_dedupe rows older than 30 days are pruned, younger ones kept")
    void prunesDedupeAfter30Days() throws SQLException {
        Instant now = Instant.parse("2021-03-31T12:00:00Z");
        insertDedupe(now.minus(Duration.ofDays(31)));
        UUID young = insertDedupe(now.minus(Duration.ofDays(29)));

        int pruned = maintenance("2021-03-31", Period.ofYears(7), Period.ofDays(180)).pruneDedupe(now);

        assertThat(pruned).isOne();
        assertThat(count("SELECT count(*) FROM audit.audit_dedupe")).isOne();
        assertThat(count("SELECT count(*) FROM audit.audit_dedupe WHERE audit_id = '" + young + "'")).isOne();
    }

    @Test
    @DisplayName("audit_quarantine rows older than the audit retention are pruned, younger ones kept")
    void prunesQuarantineAfterAuditRetention() throws SQLException {
        Instant now = Instant.parse("2021-03-31T12:00:00Z");
        insertQuarantine(Instant.parse("2014-03-30T12:00:00Z"));
        insertQuarantine(Instant.parse("2014-04-01T12:00:00Z"));

        int pruned = maintenance("2021-03-31", Period.ofYears(7), Period.ofDays(180)).pruneQuarantine(now);

        assertThat(pruned).isOne();
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine")).isOne();
    }

    @Test
    @DisplayName("the run mode, as the owner and without the digest key: an expired partition is dropped with its"
            + " anchor, the run is a RETENTION row of the console stream naming it, and it exits 0")
    void retentionRunAsOwnerExitsZero() throws SQLException {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 4));
        append(STREAM, Instant.parse("2019-04-10T08:00:00Z"));
        String[] withoutDigests = Arrays.stream(AuditDatabase.runArgs("--elioo.audit.retention-run"))
                .filter(arg -> !arg.startsWith("--AUDIT_DIGEST_"))
                .toArray(String[]::new);

        int code = SpringApplication.exit(AuditApplication.start(withoutDigests));

        assertThat(code).isZero();
        List<String> rows = strings("SELECT actor || '|' || (changes #>> '{query,after,outcome}') || '|'"
                + " || (changes #>> '{query,after,partitionsDropped}') FROM audit.audit_event"
                + " WHERE stream = 'console' AND action = 'RETENTION'");
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).startsWith("system:retention|done|").contains("audit.audit_event_y2019m04");
        assertThat(partitionsOf(AUDIT_EVENT)).doesNotContain("audit.audit_event_y2019m04");
        assertThat(anchoredSeqs(STREAM)).containsExactly(1L);
        YearMonth current = YearMonth.now(ZoneOffset.UTC);
        assertThat(partitionsOf(AUDIT_EVENT)).contains(partitionName(AUDIT_EVENT, current),
                partitionName(AUDIT_EVENT, current.plusMonths(3)));
    }

    @Test
    @DisplayName("a retention under its floor refuses the run mode's start, naming the property: no partition is dropped"
            + " and no run is recorded")
    void subFloorRetentionNeverReachesTheDrop() throws SQLException {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 4));
        createMonth(ACTIVITY_RECORD, YearMonth.of(2019, 4));
        append(STREAM, Instant.parse("2019-04-10T08:00:00Z"));
        // AUDIT_RETENTION=7 is 7 days (the y forgotten); 30d is a day short of the activity floor.
        Map<String, String> subFloor = Map.of("--AUDIT_RETENTION=7", "elioo.audit.retention (AUDIT_RETENTION)",
                "--ACTIVITY_RETENTION=30d", "elioo.activity.retention (ACTIVITY_RETENTION)");
        for (Map.Entry<String, String> setting : subFloor.entrySet()) {
            String[] args = Stream.concat(Arrays.stream(AuditDatabase.runArgs("--elioo.audit.retention-run"))
                    .filter(arg -> !arg.startsWith("--AUDIT_DIGEST_")), Stream.of(setting.getKey())).toArray(String[]::new);

            assertThatThrownBy(() -> AuditApplication.start(args)).as(setting.getKey())
                    .rootCause().isInstanceOf(IllegalArgumentException.class).hasMessageContaining(setting.getValue());
        }

        assertThat(partitionsOf(AUDIT_EVENT)).contains(partitionName(AUDIT_EVENT, YearMonth.of(2019, 4)));
        assertThat(partitionsOf(ACTIVITY_RECORD)).contains(partitionName(ACTIVITY_RECORD, YearMonth.of(2019, 4)));
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream = '" + STREAM + "'")).isOne();
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream = 'console' AND action = 'RETENTION'"))
                .isZero();
    }

    @Test
    @DisplayName("the run mode, given the runtime user's credentials as the owner's: exits 1, nothing is dropped, and"
            + " the failed run is recorded")
    void runtimeUserCannotRunRetention() throws SQLException {
        createMonth(AUDIT_EVENT, YearMonth.of(2019, 4));
        append(STREAM, Instant.parse("2019-04-10T08:00:00Z"));
        String[] asRuntime = Arrays.stream(AuditDatabase.runArgs("--elioo.audit.retention-run"))
                .map(arg -> arg.startsWith("--AUDIT_DB_MIGRATION_USER=")
                        ? "--AUDIT_DB_MIGRATION_USER=" + AuditDatabase.RUNTIME : arg)
                .map(arg -> arg.startsWith("--AUDIT_DB_MIGRATION_PASSWORD=")
                        ? "--AUDIT_DB_MIGRATION_PASSWORD=" + AuditDatabase.RUNTIME_PASSWORD : arg)
                .toArray(String[]::new);

        int code = SpringApplication.exit(AuditApplication.start(asRuntime));

        assertThat(code).isOne();
        assertThat(partitionsOf(AUDIT_EVENT)).contains("audit.audit_event_y2019m04");
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream = '" + STREAM + "'")).isOne();
        assertThat(count("SELECT count(*) FROM audit.chain_anchor")).isZero();
        // The failed run is recorded too, with nothing dropped: the runtime user may append a console row.
        assertThat(strings("SELECT (changes #>> '{query,after,outcome}') || '|' || (changes #>> '{query,after,partitionsDropped}')"
                + " FROM audit.audit_event WHERE stream = 'console' AND action = 'RETENTION'"))
                .containsExactly("failed|");
    }

    private static void execute(Connection connection, String sql) {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Until a session of the runtime user waits for a lock (at most 10 s). */
    private static void awaitRuntimeUserWaitingOnALock() throws SQLException, InterruptedException {
        try (Connection superuser = AuditDatabase.asSuperuser();
             PreparedStatement statement = superuser.prepareStatement(
                     "SELECT count(*) FROM pg_stat_activity WHERE usename = ? AND wait_event_type = 'Lock'")) {
            statement.setString(1, AuditDatabase.RUNTIME);
            for (int attempt = 0; attempt < 200; attempt++) {
                try (ResultSet rs = statement.executeQuery()) {
                    rs.next();
                    if (rs.getLong(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(50);
            }
        }
        throw new AssertionError("the verify never waited on the lock");
    }

    private static PartitionMaintenance maintenance(String today, Period auditRetention, Period activityRetention) {
        Clock clock = Clock.fixed(LocalDate.parse(today).atTime(3, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        return new PartitionMaintenance(OWNER, new DataSourceTransactionManager(OWNER),
                new PartitionMaintenance.Settings(auditRetention, activityRetention, Duration.ofDays(30), 3), clock);
    }

    /**
     * A digest of every stream head as it stands, signed and dated {@code at}, as the daily digest job writes it:
     * dated long before the verifier's now − retention, so the anchors retention writes after it stay trusted.
     */
    private static void digestAt(String at) {
        new DigestJob(JdbcClient.create(RUNTIME), new FileDigestDestination(digests), new DigestSigner(KEY),
                Clock.fixed(Instant.parse(at), ZoneOffset.UTC), new SimpleMeterRegistry()).run();
    }

    private static void append(String stream, Instant occurredAt) {
        store.append(stream, new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "Booking",
                UUID.randomUUID(), UUID.randomUUID(), "UPDATED", "user-7", "USER", List.of("patient"), occurredAt,
                "4bf92f3577b34da6a3ce929d0e0e4736", null,
                JSON.readTree("{\"status\": {\"before\": null, \"after\": \"BOOKED\"}}"), null));
    }

    /** The month's partition, made as the owner the way the run mode makes it. */
    private static void createMonth(String parent, YearMonth month) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(
                     "SELECT audit.ensure_month_partitions(?::regclass, ?::date, 1)")) {
            statement.setString(1, parent);
            statement.setString(2, month.atDay(1).toString());
            statement.execute();
        }
    }

    private static String partitionName(String parent, YearMonth month) {
        return parent + String.format("_y%04dm%02d", month.getYear(), month.getMonthValue());
    }

    private static void insertActivity(Instant occurredAt) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     INSERT INTO audit.activity_record (id, occurred_at, received_at, user_id, method, route, status,
                         duration_ms)
                     VALUES (?, ?, ?, 'user-1', 'GET', '/api/v1/appointment/patient/bookings/{id}', 200, 12)
                     """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setTimestamp(2, Timestamp.from(occurredAt));
            statement.setTimestamp(3, Timestamp.from(occurredAt));
            statement.executeUpdate();
        }
    }

    private static UUID insertDedupe(Instant receivedAt) throws SQLException {
        UUID auditId = UUID.randomUUID();
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(
                     "INSERT INTO audit.audit_dedupe (audit_id, received_at) VALUES (?, ?)")) {
            statement.setObject(1, auditId);
            statement.setTimestamp(2, Timestamp.from(receivedAt));
            statement.executeUpdate();
        }
        return auditId;
    }

    private static void insertQuarantine(Instant quarantinedAt) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement("""
                     INSERT INTO audit.audit_quarantine (id, topic, partition, record_offset, error_class, quarantined_at)
                     VALUES (?, 'appointment.audit.v1', 0, 7, 'java.lang.IllegalStateException', ?)
                     """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setTimestamp(2, Timestamp.from(quarantinedAt));
            statement.executeUpdate();
        }
    }

    /** Every partition of {@code parent} (but the default), schema-qualified, from the catalog. */
    private static List<String> partitionsOf(String parent) throws SQLException {
        return strings("""
                SELECT n.nspname || '.' || c.relname FROM pg_inherits i
                JOIN pg_class c ON c.oid = i.inhrelid JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE i.inhparent = '%s'::regclass AND c.relname NOT LIKE '%%\\_default' ORDER BY 1""".formatted(parent));
    }

    /** The partitions that hold at least one row of {@code parent}. */
    private static List<String> tablesHolding(String parent) throws SQLException {
        return strings("SELECT DISTINCT n.nspname || '.' || c.relname FROM " + parent + " t"
                + " JOIN pg_class c ON c.oid = t.tableoid JOIN pg_namespace n ON n.oid = c.relnamespace ORDER BY 1");
    }

    private static List<Long> anchoredSeqs(String stream) throws SQLException {
        return longs("SELECT seq FROM audit.chain_anchor WHERE stream = '" + stream + "' ORDER BY seq");
    }

    private static List<Long> seqs(String stream) throws SQLException {
        return longs("SELECT seq FROM audit.audit_event WHERE stream = '" + stream + "' ORDER BY seq");
    }

    /**
     * After a drop: every surviving row whose predecessor is gone has an anchor at that seq, and every
     * stream_head names a surviving row or an anchor, with its hash.
     */
    private static void assertEveryGapAndHeadChainsThroughAnAnchor() throws SQLException {
        assertThat(count("""
                SELECT count(*) FROM audit.audit_event e
                WHERE e.seq > 1
                  AND NOT EXISTS (SELECT 1 FROM audit.audit_event p WHERE p.stream = e.stream AND p.seq = e.seq - 1)
                  AND NOT EXISTS (SELECT 1 FROM audit.chain_anchor a WHERE a.stream = e.stream AND a.seq = e.seq - 1)
                """)).as("rows whose dropped predecessor has no anchor").isZero();
        assertThat(count("""
                SELECT count(*) FROM audit.stream_head h
                WHERE NOT EXISTS (SELECT 1 FROM audit.audit_event e
                                  WHERE e.stream = h.stream AND e.seq = h.last_seq AND e.hash = h.last_hash)
                  AND NOT EXISTS (SELECT 1 FROM audit.chain_anchor a
                                  WHERE a.stream = h.stream AND a.seq = h.last_seq AND a.hash = h.last_hash)
                """)).as("heads naming neither a row nor an anchor").isZero();
    }

    private static long count(String sql) throws SQLException {
        return longs(sql).getFirst();
    }

    private static List<Long> longs(String sql) throws SQLException {
        List<Long> values = new ArrayList<>();
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getLong(1));
            }
        }
        return values;
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    /**
     * A DataSource that can run one step just before the second connection asked of it after
     * {@link #beforeSecondConnection}: in verifyAll, the first lists the streams and the second opens the first
     * stream's transaction.
     */
    static final class HookedDataSource extends DelegatingDataSource {

        private final AtomicReference<Runnable> hook = new AtomicReference<>();
        private final AtomicInteger calls = new AtomicInteger();

        HookedDataSource(DataSource target) {
            super(target);
        }

        void beforeSecondConnection(Runnable step) {
            calls.set(0);
            hook.set(step);
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (hook.get() != null && calls.incrementAndGet() == 2) {
                hook.getAndSet(null).run();
            }
            return super.getConnection();
        }
    }

    /** The runtime user's side: the store that appends and the verifier that checks, as the service has them. */
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class RuntimeContext {

        @Bean
        DataSource dataSource() {
            return RUNTIME;
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-06T10:15:30Z"), ZoneOffset.UTC);
        }

        @Bean
        AuditEventStore auditEventStore(DataSource dataSource, Clock clock) {
            return new AuditEventStore(JdbcClient.create(dataSource), JsonMapper.builder().build(), clock);
        }

        @Bean
        ChainVerifier chainVerifier(DataSource dataSource, PlatformTransactionManager transactionManager, Clock clock) {
            return new ChainVerifier(dataSource, transactionManager, new FileDigestDestination(digests),
                    new DigestSigner(KEY), clock, Period.ofYears(7), java.time.Duration.ofMinutes(15));
        }
    }
}
