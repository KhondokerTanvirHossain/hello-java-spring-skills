package com.elioo.audit.chain;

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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.elioo.audit.AuditDatabase;
import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.StreamResult;
import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.digest.DigestSigner;
import com.elioo.audit.digest.FileDigestDestination;
import com.elioo.audit.digest.HeadDigest;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verification against the real schema (GUIDE §17): rows appended through {@link AuditEventStore} as the
 * runtime user, tampered with as the owner (the one user that can), verified by {@link ChainVerifier}
 * against the database and the digests a {@link DigestJob} wrote.
 */
@DisplayName("ChainVerifier")
class ChainVerifierIntegrationTest {

    private static final String STREAM = "appointment.audit.v1:0";
    private static final String OTHER = "appointment.audit.v1:1";
    private static final Instant NOW = Instant.parse("2026-12-06T10:15:30.987654Z");
    /** December has its partition; November does not, so its rows sit in the default one. */
    private static final Instant DECEMBER = Instant.parse("2026-12-06T09:00:00.123456Z");
    private static final Instant NOVEMBER = Instant.parse("2026-11-30T23:59:59.999999Z");
    private static final JsonMapper DECIMALS = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    /** The service's default audit retention, which the verifier bounds its trust in anchors by. */
    private static final Period RETENTION = Period.ofYears(7);
    private static final byte[] KEY = "local-only-digest-key-0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private static Path digests;
    private static AnnotationConfigApplicationContext context;
    private static AuditEventStore store;
    private static ChainVerifier verifier;
    private static DigestJob digestJob;

    @BeforeAll
    static void startContext() throws IOException {
        digests = Files.createTempDirectory("audit-digests");
        context = new AnnotationConfigApplicationContext(VerifierContext.class);
        store = context.getBean(AuditEventStore.class);
        verifier = context.getBean(ChainVerifier.class);
        digestJob = context.getBean(DigestJob.class);
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @AfterEach
    void clear() throws SQLException, IOException {
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate(
                    "TRUNCATE audit.audit_event, audit.audit_dedupe, audit.stream_head, audit.chain_anchor");
        }
        try (Stream<Path> files = Files.list(digests)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
    }

    @Test
    @DisplayName("an untouched chain verifies: rows across two partitions, a 22-digit fraction, a digest, two streams")
    void intactChainVerifies() {
        appendRows(STREAM, 12, UUID.randomUUID());
        appendRows("console", 3, UUID.randomUUID());
        digestJob.run();

        VerificationReport report = verifier.verifyAll();

        assertThat(report.intact()).isTrue();
        assertThat(report.checkedAt()).isEqualTo(NOW);
        assertThat(report.streams()).containsExactly(
                new StreamResult(STREAM, 12, null, null),
                new StreamResult("console", 3, null, null));
    }

    @Test
    @DisplayName("the owner editing changes of seq 7 of 12 is reported as HASH_MISMATCH at 7")
    void editAsOwnerReportedAtTheRow() throws SQLException {
        appendRows(STREAM, 12, UUID.randomUUID());

        asOwner("UPDATE audit.audit_event SET changes = '{\"status\": {\"before\": null, \"after\": \"PAID\"}}'"
                + " WHERE stream = '" + STREAM + "' AND seq = 7");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.HASH_MISMATCH);
            assertThat(result.firstBrokenSeq()).isEqualTo(7L);
        });
    }

    @Test
    @DisplayName("the owner deleting seq 5 of 12 is reported as MISSING_ROW at 5")
    void deletedRowReported() throws SQLException {
        appendRows(STREAM, 12, UUID.randomUUID());

        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq = 5");

        assertThat(verifier.verifyAll().streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.MISSING_ROW);
            assertThat(result.firstBrokenSeq()).isEqualTo(5L);
        });
    }

    @Test
    @DisplayName("stream_head moved back by the owner is reported as HEAD_MISMATCH")
    void movedHeadReported() throws SQLException {
        appendRows(STREAM, 12, UUID.randomUUID());

        asOwner("UPDATE audit.stream_head SET last_seq = 10 WHERE stream = '" + STREAM + "'");

        assertThat(verifier.verifyAll().streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.HEAD_MISMATCH);
            assertThat(result.firstBrokenSeq()).isEqualTo(10L);
        });
    }

    @Test
    @DisplayName("rows gone with an anchor in their place (a dropped partition) still verify through the anchor")
    void anchorBridgesDroppedRows() throws SQLException {
        appendRows(STREAM, 8, UUID.randomUUID());
        String hashOf3 = storedHash(STREAM, 3);

        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + STREAM + "', 3, '"
                + hashOf3 + "', now())");
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq <= 3");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isTrue();
        assertThat(report.streams()).containsExactly(new StreamResult(STREAM, 5, null, null));
    }

    @Test
    @DisplayName("rows deleted after a recent digest, with a forged anchor in their place, are MISSING_ROW:"
            + " retention cannot have dropped rows that young")
    void forgedAnchorOverYoungRowsReported() throws SQLException {
        appendRows(STREAM, 5, UUID.randomUUID());
        digestJob.run();
        appendRows(STREAM, 7, UUID.randomUUID());
        String hashOf9 = storedHash(STREAM, 9);

        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + STREAM + "', 9, '"
                + hashOf9 + "', now())");
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq BETWEEN 7 AND 9");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.MISSING_ROW);
            assertThat(result.firstBrokenSeq()).isEqualTo(7L);
        });
    }

    @Test
    @DisplayName("the newest rows deleted after a recent digest, a forged later anchor and stream_head moved onto it,"
            + " are MISSING_ROW at the first row deleted")
    void forgedTailAnchorReported() throws SQLException {
        appendRows(STREAM, 12, UUID.randomUUID());
        digestJob.run();
        String forged = "f".repeat(64);

        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + STREAM + "', 13, '"
                + forged + "', now())");
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq >= 10");
        asOwner("UPDATE audit.stream_head SET last_seq = 13, last_hash = '" + forged + "' WHERE stream = '" + STREAM
                + "'");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.MISSING_ROW);
            assertThat(result.firstBrokenSeq()).isEqualTo(10L);
        });
    }

    @Test
    @DisplayName("an anchor over rows a digest saw before now − retention + 31 days still bridges them;"
            + " a digest a day inside that bound makes the same gap MISSING_ROW")
    void anchorTrustedOnlyBeyondTheRetentionBound() throws SQLException {
        appendRows(STREAM, 8, UUID.randomUUID());
        String hashOf3 = storedHash(STREAM, 3);
        HeadDigest.Head headAt2 = new HeadDigest.Head(STREAM, 2, storedHash(STREAM, 2));
        Instant bound = NOW.atOffset(ZoneOffset.UTC).minus(RETENTION).plusDays(31).toInstant();
        FileDigestDestination destination = new FileDigestDestination(digests);
        DigestSigner signer = new DigestSigner(KEY);
        destination.write(signer.sign(bound.minusSeconds(86_400), List.of(headAt2)));

        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + STREAM + "', 3, '"
                + hashOf3 + "', now())");
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq <= 3");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isTrue();
        assertThat(report.streams()).containsExactly(new StreamResult(STREAM, 5, null, null));

        destination.write(signer.sign(bound.plusSeconds(86_400), List.of(headAt2)));
        assertThat(verifier.verifyAll().streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.MISSING_ROW);
            assertThat(result.firstBrokenSeq()).isEqualTo(1L);
        });
    }

    @Test
    @DisplayName("rows written after a recent digest that does not name the stream, then deleted with an anchor in"
            + " their place, are MISSING_ROW: that digest attests the stream's head was 0")
    void digestOmittingTheStreamStillBoundsTheAnchor() throws SQLException {
        new FileDigestDestination(digests).write(new DigestSigner(KEY).sign(NOW.minusSeconds(86_400), List.of()));
        appendRows(STREAM, 8, UUID.randomUUID());
        String hashOf3 = storedHash(STREAM, 3);

        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + STREAM + "', 3, '"
                + hashOf3 + "', now())");
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq <= 3");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.MISSING_ROW);
            assertThat(result.firstBrokenSeq()).isEqualTo(1L);
        });
    }

    @Test
    @DisplayName("a digest older than the retention bound that does not name the stream still lets a retention drop pass")
    void oldDigestOmittingTheStreamStillBridges() throws SQLException {
        Instant bound = NOW.atOffset(ZoneOffset.UTC).minus(RETENTION).plusDays(31).toInstant();
        new FileDigestDestination(digests).write(new DigestSigner(KEY).sign(bound.minusSeconds(86_400), List.of()));
        appendRows(STREAM, 8, UUID.randomUUID());
        String hashOf3 = storedHash(STREAM, 3);

        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + STREAM + "', 3, '"
                + hashOf3 + "', now())");
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + STREAM + "' AND seq <= 3");

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isTrue();
        assertThat(report.streams()).containsExactly(new StreamResult(STREAM, 5, null, null));
    }

    @Test
    @DisplayName("every stream is enumerated: several with events, one with only a head, one with only an anchor")
    void enumeratesEveryStream() throws SQLException {
        appendRows("a-stream", 2, UUID.randomUUID());
        appendRows("b-stream", 2, UUID.randomUUID());
        appendRows("console", 1, UUID.randomUUID());
        asOwner("INSERT INTO audit.stream_head (stream, last_seq, last_hash) VALUES ('only-head', 0, '"
                + ChainHash.GENESIS + "')");
        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('only-anchor', 4, '"
                + "e".repeat(64) + "', now())");

        VerificationReport report = verifier.verifyAll();

        assertThat(report.streams()).extracting(StreamResult::stream)
                .containsExactlyInAnyOrder("a-stream", "b-stream", "console", "only-head", "only-anchor");
        assertThat(report.streams()).filteredOn(result -> result.stream().equals("only-head")).singleElement()
                .satisfies(result -> assertThat(result.problem()).isNull());
    }

    @Test
    @DisplayName("verify waits on the database longer than the pool's socketTimeout; a plain query on that pool does not")
    void verifyOutlivesThePoolsSocketTimeout() throws Exception {
        try (SingleConnectionDataSource pooled = shortSocketTimeout()) {
            Thread holder = holdTableLock(Duration.ofMillis(2500));
            VerificationReport report;
            try {
                report = verifierOn(pooled, Duration.ofSeconds(30)).verifyAll();
            } finally {
                holder.join();
            }
            assertThat(report.intact()).isTrue();
            assertThat(pooled.getConnection().getNetworkTimeout()).as("the pool's timeout is back").isEqualTo(1000);
        }
        try (SingleConnectionDataSource pooled = shortSocketTimeout()) {
            Thread holder = holdTableLock(Duration.ofMillis(2500));
            try {
                assertThatThrownBy(() -> new JdbcTemplate(pooled).queryForList("SELECT 1 FROM audit.audit_event"))
                        .isInstanceOf(DataAccessException.class);
            } finally {
                holder.join();
            }
        }
    }

    @Test
    @DisplayName("a verify that fails still gives the connection its pooled network timeout back")
    void failedVerifyRestoresTheNetworkTimeout() throws Exception {
        try (SingleConnectionDataSource pooled = shortSocketTimeout()) {
            try (Statement statement = pooled.getConnection().createStatement()) {
                statement.execute("SET lock_timeout = '300ms'");
            }
            Thread holder = holdTableLock(Duration.ofMillis(2000));
            try {
                assertThatThrownBy(() -> verifierOn(pooled, Duration.ofSeconds(30)).verifyAll())
                        .isInstanceOf(DataAccessException.class);
            } finally {
                holder.join();
            }
            assertThat(pooled.getConnection().getNetworkTimeout()).isEqualTo(1000);
        }
    }

    /** One connection as the runtime user with the pool's socketTimeout cut to 1 s (the property is in seconds). */
    private static SingleConnectionDataSource shortSocketTimeout() {
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource(AuditDatabase.POSTGRES.getJdbcUrl(),
                AuditDatabase.RUNTIME, AuditDatabase.RUNTIME_PASSWORD, true);
        Properties properties = new Properties();
        properties.setProperty("socketTimeout", "1");
        dataSource.setConnectionProperties(properties);
        return dataSource;
    }

    private static ChainVerifier verifierOn(DataSource dataSource, Duration verifyTimeout) {
        return new ChainVerifier(dataSource, new DataSourceTransactionManager(dataSource),
                new FileDigestDestination(digests), new DigestSigner(KEY), Clock.fixed(NOW, ZoneOffset.UTC), RETENTION,
                verifyTimeout);
    }

    /** As the owner, holds an exclusive lock on audit_event for {@code hold}; returns once it is held. */
    private static Thread holdTableLock(Duration hold) throws InterruptedException {
        CountDownLatch locked = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
                owner.setAutoCommit(false);
                statement.execute("LOCK TABLE audit.audit_event IN ACCESS EXCLUSIVE MODE");
                locked.countDown();
                Thread.sleep(hold.toMillis());
                owner.commit();
            } catch (SQLException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        holder.start();
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        return holder;
    }

    @Test
    @DisplayName("the owner rewriting seq 3 and every later hash and the head is caught by the digest: DIGEST_MISMATCH")
    void ownerRewriteCaughtByDigest() throws SQLException {
        appendRows(STREAM, 12, UUID.randomUUID());
        HeadDigest digest = digestJob.run();
        assertThat(digest.heads()).containsExactly(new HeadDigest.Head(STREAM, 12, storedHash(STREAM, 12)));

        rewriteFrom(STREAM, 3);

        VerificationReport report = verifier.verifyAll();
        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).singleElement().satisfies(result -> {
            assertThat(result.problem()).isEqualTo(Problem.DIGEST_MISMATCH);
            assertThat(result.firstBrokenSeq()).isEqualTo(12L);
        });
    }

    @Test
    @DisplayName("a digest file edited after it was written is reported as DIGEST_SIGNATURE_INVALID; a corrupt one too")
    void tamperedDigestReported() throws IOException {
        appendRows(STREAM, 4, UUID.randomUUID());
        HeadDigest digest = digestJob.run();
        Path file = digests.resolve(digest.name());
        String json = Files.readString(file);
        Files.writeString(file, json.replace(digest.heads().getFirst().lastHash(), "f".repeat(64)));

        VerificationReport tampered = verifier.verifyAll();

        assertThat(tampered.intact()).isFalse();
        assertThat(tampered.streams()).containsExactly(
                new StreamResult(STREAM, 4, 4L, Problem.DIGEST_SIGNATURE_INVALID),
                new StreamResult(digest.name(), 0, null, Problem.DIGEST_SIGNATURE_INVALID));

        Files.writeString(file, "{\"createdAt\": \"not a digest");
        VerificationReport corrupt = verifier.verifyAll();
        assertThat(corrupt.intact()).isFalse();
        assertThat(corrupt.streams()).contains(new StreamResult(digest.name(), 0, null, Problem.DIGEST_SIGNATURE_INVALID));
    }

    @Test
    @DisplayName("a digest naming no stream is still checked: one signed with another key, one with its heads stripped")
    void digestWithoutHeadsStillChecked() throws IOException {
        appendRows(STREAM, 4, UUID.randomUUID());
        HeadDigest stripped = digestJob.run();
        Path file = digests.resolve(stripped.name());
        Files.write(file, new HeadDigest(stripped.createdAt(), List.of(), stripped.signature()).toJson());
        HeadDigest otherKey = new DigestSigner("another-local-digest-key-0123456789abcd".getBytes(StandardCharsets.UTF_8))
                .sign(NOW.minusSeconds(86_400), List.of());
        new FileDigestDestination(digests).write(otherKey);

        VerificationReport report = verifier.verifyAll();

        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).containsExactly(
                new StreamResult(STREAM, 4, null, null),
                new StreamResult(otherKey.name(), 0, null, Problem.DIGEST_SIGNATURE_INVALID),
                new StreamResult(stripped.name(), 0, null, Problem.DIGEST_SIGNATURE_INVALID));
    }

    @Test
    @DisplayName("a digest that no longer parses, or whose heads were stripped, is reported by every scope: entity,"
            + " untenanted and tenant, as verifyAll reports it, and none of them says intact")
    void rejectedDigestReportedInEveryScope() throws IOException {
        UUID entity = UUID.randomUUID();
        appendRows(STREAM, 2, entity);
        appendTenantRows("acme/" + STREAM, "acme", 2);
        HeadDigest garbled = digestJob.run();
        Files.writeString(digests.resolve(garbled.name()), "{\"createdAt\": \"not a digest");
        HeadDigest stripped = new DigestSigner(KEY).sign(NOW.minusSeconds(86_400),
                List.of(new HeadDigest.Head("acme/" + STREAM, 2, "0".repeat(64))));
        new FileDigestDestination(digests).write(new HeadDigest(stripped.createdAt(), List.of(), stripped.signature()));
        StreamResult garbledDigest = new StreamResult(garbled.name(), 0, null, Problem.DIGEST_SIGNATURE_INVALID);
        StreamResult strippedDigest = new StreamResult(stripped.name(), 0, null, Problem.DIGEST_SIGNATURE_INVALID);

        VerificationReport entityReport = verifier.verifyEntity("Booking", entity);
        VerificationReport untenanted = verifier.verifyUntenanted();
        VerificationReport tenant = verifier.verifyTenant("acme");
        VerificationReport snapshot = verifier.verifyTenantSnapshot("acme").report();

        assertThat(List.of(entityReport, untenanted, tenant, snapshot)).allSatisfy(report -> {
            assertThat(report.intact()).isFalse();
            assertThat(report.streams()).endsWith(strippedDigest, garbledDigest);
        });
        assertThat(entityReport.streams().getFirst()).isEqualTo(new StreamResult(STREAM, 2, null, null));
        assertThat(untenanted.streams().getFirst()).isEqualTo(new StreamResult(STREAM, 2, null, null));
        assertThat(tenant.streams().getFirst()).isEqualTo(new StreamResult("acme/" + STREAM, 2, null, null));
        assertThat(verifier.verifyAll().streams()).endsWith(strippedDigest, garbledDigest);
    }

    @Test
    @DisplayName("verifying an entity checks every stream holding it, and only those")
    void verifyEntityChecksItsStreams() throws SQLException {
        UUID entity = UUID.randomUUID();
        appendRows(STREAM, 3, entity);
        appendRows(OTHER, 2, entity);
        appendRows("appointment.audit.v1:2", 4, UUID.randomUUID());
        asOwner("UPDATE audit.audit_event SET actor = 'someone-else' WHERE stream = 'appointment.audit.v1:2' AND seq = 2");

        VerificationReport intact = verifier.verifyEntity("Booking", entity);

        assertThat(intact.intact()).isTrue();
        assertThat(intact.streams()).containsExactly(new StreamResult(STREAM, 3, null, null),
                new StreamResult(OTHER, 2, null, null));

        asOwner("UPDATE audit.audit_event SET actor = 'someone-else' WHERE stream = '" + OTHER + "' AND seq = 2");
        VerificationReport broken = verifier.verifyEntity("Booking", entity);
        assertThat(broken.intact()).isFalse();
        assertThat(broken.streams()).containsExactly(new StreamResult(STREAM, 3, null, null),
                new StreamResult(OTHER, 2, 2L, Problem.HASH_MISMATCH));
        assertThat(verifier.verifyEntity("Booking", UUID.randomUUID()).streams()).isEmpty();
    }

    @Test
    @DisplayName("the owner changing the tenant_id of seq 2 of a tenant's stream to another tenant is reported as"
            + " TENANT_MISMATCH at 2")
    void tenantColumnTamperingIsReported() throws SQLException {
        appendTenantRows("acme/" + STREAM, "acme", 3);
        appendTenantRows("beta/" + STREAM, "beta", 2);

        asOwner("UPDATE audit.audit_event SET tenant_id = 'beta' WHERE stream = 'acme/" + STREAM + "' AND seq = 2");

        VerificationReport report = verifier.verifyAll();

        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).containsExactly(
                new StreamResult("acme/" + STREAM, 2, 2L, Problem.TENANT_MISMATCH),
                new StreamResult("beta/" + STREAM, 2, null, null));
    }

    @Test
    @DisplayName("a tenant set on a row of a stream of no tenant, or unset on a tenant's stream, is TENANT_MISMATCH too")
    void tenantColumnOnTheWrongStreamIsReported() throws SQLException {
        appendRows(STREAM, 2, UUID.randomUUID());
        appendTenantRows("acme/" + STREAM, "acme", 2);

        asOwner("UPDATE audit.audit_event SET tenant_id = 'acme' WHERE stream = '" + STREAM + "' AND seq = 1");
        asOwner("UPDATE audit.audit_event SET tenant_id = NULL WHERE stream = 'acme/" + STREAM + "' AND seq = 2");

        assertThat(verifier.verifyAll().streams()).containsExactly(
                new StreamResult("acme/" + STREAM, 2, 2L, Problem.TENANT_MISMATCH),
                new StreamResult(STREAM, 1, 1L, Problem.TENANT_MISMATCH));
    }

    @Test
    @DisplayName("verifyTenant checks the streams of that tenant only, not another's whose slug starts the same;"
            + " a name that is not a slug is refused")
    void verifyTenantChecksOneTenantsStreams() throws SQLException {
        appendTenantRows("acme/" + STREAM, "acme", 3);
        appendTenantRows("acme/" + OTHER, "acme", 1);
        appendTenantRows("acme-eu/" + STREAM, "acme-eu", 2);
        appendRows(STREAM, 2, UUID.randomUUID());

        VerificationReport report = verifier.verifyTenant("acme");

        assertThat(report.streams()).containsExactly(
                new StreamResult("acme/" + STREAM, 3, null, null),
                new StreamResult("acme/" + OTHER, 1, null, null));
        assertThat(verifier.verifyTenant("nobody").streams()).isEmpty();
        assertThatThrownBy(() -> verifier.verifyTenant("%")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> verifier.verifyTenant(null)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * {@code count} rows on {@code stream}, every one about {@code entityId}; occurred_at alternates between
     * November and December, so the stream's rows straddle two partitions out of seq order; row 2 carries a
     * 22-digit fraction.
     */
    private static void appendRows(String stream, int count, UUID entityId) {
        for (int i = 1; i <= count; i++) {
            String changes = i == 2
                    ? "{\"fee\": {\"before\": 1.0000000000000000000001, \"after\": 2.50}}"
                    : "{\"status\": {\"before\": null, \"after\": \"BOOKED-" + i + "\"}}";
            Instant occurredAt = (i % 2 == 0 ? NOVEMBER : DECEMBER).plusSeconds(i);
            store.append(stream, new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "Booking", entityId,
                    UUID.randomUUID(), "UPDATED", "user-7", "USER", List.of("patient"), occurredAt,
                    "4bf92f3577b34da6a3ce929d0e0e4736", null, DECIMALS.readTree(changes), null));
        }
    }

    private static void appendTenantRows(String stream, String tenant, int count) {
        for (int i = 1; i <= count; i++) {
            store.append(stream, tenant, new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", "Booking",
                    UUID.randomUUID(), UUID.randomUUID(), "UPDATED", "user-7", "USER", List.of("patient"),
                    DECEMBER.plusSeconds(i), "4bf92f3577b34da6a3ce929d0e0e4736", null,
                    DECIMALS.readTree("{\"status\": {\"before\": null, \"after\": \"BOOKED-" + i + "\"}}"), null));
        }
    }

    private static void asOwner(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            assertThat(statement.executeUpdate(sql)).as(sql).isPositive();
        }
    }

    private static String storedHash(String stream, long seq) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(
                     "SELECT hash FROM audit.audit_event WHERE stream = ? AND seq = ?")) {
            statement.setString(1, stream);
            statement.setLong(2, seq);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    /**
     * What an owner who knows the scheme can do: edit row {@code fromSeq}, then recompute its hash and every
     * later row's prev_hash and hash, and move stream_head to the new last hash. The chain is then
     * consistent; only a digest written before remembers the old head.
     */
    private static void rewriteFrom(String stream, long fromSeq) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner()) {
            owner.setAutoCommit(false);
            try (Statement edit = owner.createStatement()) {
                edit.executeUpdate("UPDATE audit.audit_event SET actor = 'someone-else' WHERE stream = '" + stream
                        + "' AND seq = " + fromSeq);
            }
            List<ChainRow> rows = new ArrayList<>();
            String prevHash = null;
            try (PreparedStatement read = owner.prepareStatement("""
                    SELECT stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id, action,
                        actor, actor_type, actor_roles, occurred_at, received_at, trace_id, client_request_id,
                        changes::text AS changes, purpose, prev_hash
                    FROM audit.audit_event WHERE stream = ? AND seq >= ? ORDER BY seq""")) {
                read.setString(1, stream);
                read.setLong(2, fromSeq);
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        if (prevHash == null) {
                            prevHash = rs.getString("prev_hash");
                        }
                        rows.add(row(rs));
                    }
                }
            }
            try (PreparedStatement update = owner.prepareStatement(
                    "UPDATE audit.audit_event SET prev_hash = ?, hash = ? WHERE stream = ? AND seq = ?")) {
                for (ChainRow row : rows) {
                    String hash = ChainHash.next(prevHash, row);
                    update.setString(1, prevHash);
                    update.setString(2, hash);
                    update.setString(3, stream);
                    update.setLong(4, row.seq());
                    update.executeUpdate();
                    prevHash = hash;
                }
            }
            try (PreparedStatement head = owner.prepareStatement(
                    "UPDATE audit.stream_head SET last_hash = ? WHERE stream = ?")) {
                head.setString(1, prevHash);
                head.setString(2, stream);
                head.executeUpdate();
            }
            owner.commit();
        }
    }

    private static ChainRow row(ResultSet rs) throws SQLException {
        return new ChainRow(rs.getString("stream"), rs.getLong("seq"), rs.getObject("audit_id", UUID.class),
                rs.getString("service"), rs.getString("service_version"), rs.getString("entity_type"),
                rs.getObject("entity_id", UUID.class), rs.getObject("subject_id", UUID.class), rs.getString("action"),
                rs.getString("actor"), rs.getString("actor_type"),
                List.of((String[]) rs.getArray("actor_roles").getArray()),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getObject("received_at", OffsetDateTime.class).toInstant(), rs.getString("trace_id"),
                rs.getString("client_request_id"), DECIMALS.readTree(rs.getString("changes")), rs.getString("purpose"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class VerifierContext {

        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(AuditDatabase.POSTGRES.getJdbcUrl(), AuditDatabase.RUNTIME,
                    AuditDatabase.RUNTIME_PASSWORD);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        JdbcClient jdbcClient(DataSource dataSource) {
            return JdbcClient.create(dataSource);
        }

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        AuditEventStore auditEventStore(JdbcClient jdbcClient, Clock clock) {
            return new AuditEventStore(jdbcClient, JsonMapper.builder().build(), clock);
        }

        @Bean
        FileDigestDestination digestDestination() {
            return new FileDigestDestination(digests);
        }

        @Bean
        DigestSigner digestSigner() {
            return new DigestSigner(KEY);
        }

        @Bean
        ChainVerifier chainVerifier(DataSource dataSource, PlatformTransactionManager transactionManager,
                FileDigestDestination destination, DigestSigner signer, Clock clock) {
            return new ChainVerifier(dataSource, transactionManager, destination, signer, clock, RETENTION,
                    Duration.ofMinutes(15));
        }

        @Bean
        DigestJob digestJob(JdbcClient jdbcClient, FileDigestDestination destination, DigestSigner signer, Clock clock) {
            return new DigestJob(jdbcClient, destination, signer, clock, new SimpleMeterRegistry());
        }
    }
}
