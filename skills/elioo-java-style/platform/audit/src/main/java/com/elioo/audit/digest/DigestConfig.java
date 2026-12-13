package com.elioo.audit.digest;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Period;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.config.AuditServiceProperties;

import io.micrometer.core.instrument.MeterRegistry;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

/**
 * The digests and the verifier (GUIDE §17), in every run but migrate and retention, which use neither: the destination
 * ({@code elioo.audit.digest-destination}), the signer ({@code elioo.audit.digest-key}) and the
 * {@link ChainVerifier}. Both settings are required there: an empty one, a destination of neither
 * {@code s3://bucket/prefix} nor {@code file:/dir} form, or a key under 32 bytes refuses the start, since
 * the service would otherwise run without the one check a database owner cannot defeat. The digest and
 * verify jobs are scheduled in the service run only ({@link Jobs}).
 *
 * <p>An {@code s3://} destination: endpoint {@code elioo.audit.digest-s3-endpoint} and region
 * {@code elioo.audit.digest-s3-region} (the SDK's own defaults when empty), credentials from the AWS
 * default chain (environment, web identity, instance or task role): never a property of this service.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(DigestConfig.UsesDigests.class)
public class DigestConfig {

    private static final String DESTINATION = "elioo.audit.digest-destination (AUDIT_DIGEST_DESTINATION)";
    private static final String KEY = "elioo.audit.digest-key (AUDIT_DIGEST_KEY)";
    /** An S3 bucket name: 3 to 63 lower-case letters, digits, dots and hyphens, a letter or digit at each end. */
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    @Bean
    public DigestSigner digestSigner(AuditServiceProperties audit) {
        return signer(audit.digestKey());
    }

    /** An S3 destination is closed with the context, and its client with it. */
    @Bean
    public DigestDestination digestDestination(AuditServiceProperties audit, Clock clock) {
        return destination(audit.digestDestination(), () -> s3Client(audit), audit.retention(), clock);
    }

    @Bean
    public ChainVerifier chainVerifier(DataSource dataSource, PlatformTransactionManager transactionManager,
            DigestDestination digestDestination, DigestSigner digestSigner, Clock clock, AuditServiceProperties audit) {
        return new ChainVerifier(dataSource, transactionManager, digestDestination, digestSigner, clock,
                audit.retention(), audit.verify().socketTimeout());
    }

    /**
     * The signer for {@code key}'s UTF-8 bytes.
     *
     * @throws IllegalStateException the key is empty or shorter than 32 bytes; the message never quotes it
     */
    static DigestSigner signer(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(KEY + " is empty: head digests cannot be signed or checked. Set a"
                    + " random secret of at least " + DigestSigner.MIN_KEY_BYTES + " bytes from the secret store.");
        }
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < DigestSigner.MIN_KEY_BYTES) {
            throw new IllegalStateException(KEY + " is shorter than " + DigestSigner.MIN_KEY_BYTES + " bytes.");
        }
        return new DigestSigner(bytes);
    }

    /**
     * The destination {@code spec} names: {@code s3://bucket/prefix} or {@code file:/dir}.
     *
     * @param s3 makes the S3 client, called for an {@code s3://} destination only
     * @throws IllegalStateException the spec is empty or of neither form
     */
    static DigestDestination destination(String spec, Supplier<S3Client> s3, Period retention, Clock clock) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalStateException(DESTINATION + " is empty: the daily head digest would have nowhere to"
                    + " go. Set s3://bucket/prefix (a bucket with object lock) or file:/dir.");
        }
        if (spec.startsWith("s3://")) {
            String location = spec.substring("s3://".length());
            int slash = location.indexOf('/');
            String bucket = slash < 0 ? location : location.substring(0, slash);
            if (!BUCKET.matcher(bucket).matches()) {
                throw new IllegalStateException(DESTINATION + " names no valid bucket: s3://bucket/prefix, the bucket"
                        + " in lower case.");
            }
            return new S3DigestDestination(s3.get(), bucket, slash < 0 ? "" : location.substring(slash + 1), retention,
                    clock);
        }
        if (spec.startsWith("file:")) {
            return new FileDigestDestination(directory(spec));
        }
        throw new IllegalStateException(DESTINATION + " is neither s3://bucket/prefix nor file:/dir.");
    }

    private static Path directory(String spec) {
        try {
            URI uri = new URI(spec);
            if (uri.isOpaque()) {
                throw new IllegalArgumentException("relative");
            }
            return Path.of(uri);
        } catch (URISyntaxException | IllegalArgumentException | FileSystemNotFoundException e) {
            throw new IllegalStateException(DESTINATION + " is not an absolute file:/dir.", e);
        }
    }

    /** The S3 client the digests and the tenant export share: endpoint and region from the settings, credentials from the AWS chain. */
    public static S3Client s3Client(AuditServiceProperties audit) {
        S3ClientBuilder builder = S3Client.builder().credentialsProvider(DefaultCredentialsProvider.builder().build());
        if (audit.digestS3Endpoint() != null && !audit.digestS3Endpoint().isBlank()) {
            // An endpoint of its own (MinIO, another S3-compatible store) addresses buckets by path.
            builder.endpointOverride(URI.create(audit.digestS3Endpoint())).forcePathStyle(true);
        }
        if (audit.digestS3Region() != null && !audit.digestS3Region().isBlank()) {
            builder.region(Region.of(audit.digestS3Region()));
        }
        return builder.build();
    }

    /** The jobs, at their crons: in the service run only, never in a one-shot run mode. */
    @Configuration(proxyBeanMethods = false)
    @Conditional(ServiceRun.class)
    @EnableScheduling
    static class Jobs {

        @Bean
        public DigestJob digestJob(JdbcClient jdbcClient, DigestDestination digestDestination, DigestSigner digestSigner,
                Clock clock, MeterRegistry meterRegistry) {
            return new DigestJob(jdbcClient, digestDestination, digestSigner, clock, meterRegistry);
        }

        @Bean
        public VerifyJob verifyJob(ChainVerifier chainVerifier, MeterRegistry meterRegistry) {
            return new VerifyJob(chainVerifier, meterRegistry);
        }
    }

    private static RunMode mode(ConditionContext context) {
        return RunMode.valueOf(context.getEnvironment()
                .getProperty(AuditApplication.RUN_MODE_PROPERTY, RunMode.SERVICE.name()));
    }

    /**
     * Every run but migrate, which only changes the schema, and retention, which drops and prunes as the owner: neither
     * signs nor checks a digest, so neither holds the key beside the owner's password.
     */
    static final class UsesDigests implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            RunMode mode = mode(context);
            return mode != RunMode.MIGRATE && mode != RunMode.RETENTION;
        }
    }

    /** The service run. */
    static final class ServiceRun implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return mode(context) == RunMode.SERVICE;
        }
    }
}
