package com.elioo.audit.digest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ObjectLockMode;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Digests on an object-locked bucket (GUIDE §17), against MinIO: each digest is put under compliance
 * retention, so nobody, the bucket's owner included, can delete or replace it before it expires.
 */
@DisplayName("S3DigestDestination")
class S3DigestDestinationIntegrationTest {

    /**
     * MinIO, pinned by tag (A11). The upstream minio/minio images are no longer published to a public
     * registry; this is the last Bitnami build, kept frozen under bitnamilegacy.
     */
    private static final GenericContainer<?> MINIO = new GenericContainer<>("bitnamilegacy/minio:2025.7.23-debian-12-r5")
            .withEnv("MINIO_ROOT_USER", "audit-test")
            .withEnv("MINIO_ROOT_PASSWORD", "audit-test-local-only")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000));
    private static final String BUCKET = "audit-digests";
    private static final Instant NOW = Instant.parse("2026-12-06T02:30:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Period RETENTION = Period.ofYears(7);
    private static final DigestSigner SIGNER =
            new DigestSigner("local-only-digest-key-0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final List<HeadDigest.Head> HEADS = List.of(new HeadDigest.Head("console", 3, "b".repeat(64)));

    private static S3Client s3;

    @BeforeAll
    static void start() {
        MINIO.start();
        s3 = S3Client.builder()
                .endpointOverride(URI.create("http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("audit-test", "audit-test-local-only")))
                .forcePathStyle(true)
                .build();
        s3.createBucket(request -> request.bucket(BUCKET).objectLockEnabledForBucket(true));
    }

    @AfterAll
    static void stop() {
        if (s3 != null) {
            s3.close();
        }
        MINIO.stop();
    }

    @Test
    @DisplayName("a digest is put under its prefix with retention mode COMPLIANCE until now + elioo.audit.retention")
    void writesToObjectLockedBucket() {
        S3DigestDestination destination = new S3DigestDestination(s3, BUCKET, "locked", RETENTION, CLOCK);
        HeadDigest digest = SIGNER.sign(NOW, HEADS);

        destination.write(digest);

        String key = "locked/" + digest.name();
        var retention = s3.getObjectRetention(request -> request.bucket(BUCKET).key(key)).retention();
        assertThat(retention.mode()).isEqualTo(ObjectLockRetentionMode.COMPLIANCE);
        assertThat(retention.retainUntilDate()).isEqualTo(Instant.parse("2033-12-06T02:30:00Z"));
        assertThat(s3.headObject(request -> request.bucket(BUCKET).key(key)).objectLockMode())
                .isEqualTo(ObjectLockMode.COMPLIANCE);
    }

    @Test
    @DisplayName("a written digest can be neither deleted nor written again under its name")
    void overwriteRefused() {
        S3DigestDestination destination = new S3DigestDestination(s3, BUCKET, "overwrite/", RETENTION, CLOCK);
        HeadDigest digest = SIGNER.sign(NOW, HEADS);
        destination.write(digest);
        String key = "overwrite/" + digest.name();
        ObjectVersion version = s3.listObjectVersions(request -> request.bucket(BUCKET).prefix(key)).versions().getFirst();

        assertThatThrownBy(() -> s3.deleteObject(request -> request.bucket(BUCKET).key(key).versionId(version.versionId())))
                .isInstanceOf(S3Exception.class);
        assertThatThrownBy(() -> destination.write(digest)).isInstanceOf(IllegalStateException.class);
        assertThat(destination.read(digest.name())).hasValueSatisfying(
                bytes -> assertThat(HeadDigest.fromJson(bytes)).isEqualTo(digest));
        assertThat(s3.listObjectVersions(request -> request.bucket(BUCKET).prefix(key)).versions()).hasSize(1);
    }

    @Test
    @DisplayName("readAll returns what was written, oldest first; latestNames newest first; read by name")
    void readAllReturnsWritten() {
        S3DigestDestination destination = new S3DigestDestination(s3, BUCKET, "read", RETENTION, CLOCK);
        HeadDigest older = SIGNER.sign(NOW.minusSeconds(86_400), HEADS);
        HeadDigest newer = SIGNER.sign(NOW, HEADS);
        destination.write(newer);
        destination.write(older);
        s3.putObject(request -> request.bucket(BUCKET).key("read/notes.txt"),
                RequestBody.fromString("not a digest"));

        assertThat(destination.readAll()).containsExactly(older, newer);
        assertThat(destination.latestNames(1)).containsExactly(newer.name());
        assertThat(destination.read(older.name())).isPresent();
        assertThat(destination.read("audit-heads-20200101T000000Z.json")).isEmpty();
        assertThat(destination.read("../locked/whatever.json")).isEmpty();
    }
}
