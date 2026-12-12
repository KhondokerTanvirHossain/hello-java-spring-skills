package com.elioo.audit.config;

import java.time.Duration;
import java.time.Period;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.audit.*} (GUIDE §17), set in {@code application.properties} from the environment.
 *
 * @param topics            the {@code <service>.audit.v1} topics the service consumes; none starts no audit listener
 * @param retention         how long an audit row is kept, counted from its {@code occurred_at}
 * @param dedupeRetention   how long an {@code audit_dedupe} row is kept: well past the topic's own 7 days
 * @param partitionsAhead   how many months beyond the current one the retention run mode keeps partitions for
 * @param digestDestination where the daily head digest goes: {@code s3://bucket/prefix} or {@code file:/dir}; required
 *                          in every run but migrate (digest/DigestConfig)
 * @param digestKey         the HMAC-SHA-256 key that signs the digests, at least 32 bytes; never logged, and left
 *                          out of {@link #toString()}
 * @param digestS3Endpoint  the S3 endpoint for an {@code s3://} destination; blank is the SDK's own
 * @param digestS3Region    the S3 region for an {@code s3://} destination; blank is the SDK's default chain
 * @param digestCron        when the digest job runs (Spring cron, always UTC)
 * @param verifyCron        when the verification job runs
 * @param traceUrlTemplate  a link to the tracing backend with {@code {traceId}} in it; blank shows the id only
 * @param verify            how the verification reads the database
 * @param console           the auditors' console
 * @param activity          the gateway's activity records; bound from {@code elioo.activity.*}
 * @param tenancy           the tenant registry's commands (T§5.7); off by default
 */
@ConfigurationProperties("elioo.audit")
@Validated
public record AuditServiceProperties(
        @NotNull List<String> topics,
        @NotNull Period retention,
        @NotNull Duration dedupeRetention,
        @Min(1) int partitionsAhead,
        String digestDestination,
        String digestKey,
        String digestS3Endpoint,
        String digestS3Region,
        @NotNull String digestCron,
        @NotNull String verifyCron,
        String traceUrlTemplate,
        @Valid @NotNull @DefaultValue Verify verify,
        @Valid @NotNull Console console,
        @Valid @NotNull Activity activity,
        @Valid @NotNull @DefaultValue Tenancy tenancy) {

    /** Every setting but the digest key, which is a secret: shown as set or not. */
    @Override
    public String toString() {
        return "AuditServiceProperties[topics=" + topics + ", retention=" + retention + ", dedupeRetention="
                + dedupeRetention + ", partitionsAhead=" + partitionsAhead + ", digestDestination=" + digestDestination
                + ", digestKey=" + (digestKey == null || digestKey.isEmpty() ? "(none)" : "(set)")
                + ", digestS3Endpoint=" + digestS3Endpoint + ", digestS3Region=" + digestS3Region + ", digestCron="
                + digestCron + ", verifyCron=" + verifyCron + ", traceUrlTemplate=" + traceUrlTemplate + ", verify=" + verify + ", console="
                + console + ", activity=" + activity + ", tenancy=" + tenancy + "]";
    }

    /**
     * {@code elioo.audit.verify.*}.
     *
     * @param socketTimeout the longest the verification waits on the database for one answer, in place of the
     *                      pool's socketTimeout; zero waits without bound
     */
    public record Verify(@NotNull @DefaultValue("15m") Duration socketTimeout) {
    }

    /**
     * {@code elioo.audit.console.*}.
     *
     * @param enabled      whether the console is served
     * @param sessionIdle  how long a console session may sit idle
     * @param sessionMax   how long a console session lasts from its sign-in, however busy: the roles read at sign-in
     *                     hold no longer than this
     * @param cookieSecure whether the session cookie is sent over HTTPS only
     */
    public record Console(boolean enabled, @NotNull Duration sessionIdle, @NotNull Duration sessionMax,
            boolean cookieSecure) {
    }

    /**
     * The activity records' topic and retention: {@code elioo.activity.topic} and
     * {@code elioo.activity.retention}, which {@code application.properties} also gives to this record.
     *
     * @param topic     the gateway's activity topic
     * @param retention how long an activity record is kept
     */
    public record Activity(@NotBlank String topic, @NotNull Duration retention) {
    }

    /**
     * {@code elioo.audit.tenancy.*} (T§5.7). A record with a {@code tenant-id} header is chained per tenant whatever
     * this says; what it switches is the registry's commands (removal, and the tenant export).
     *
     * @param enabled           whether the service answers the registry's {@code remove-audit} and {@code export}
     *                          commands; needs both URIs below
     * @param issuerBaseUri     the base of the tenant realms' issuers, for the console's tenant sign-in
     * @param realmPrefix       the prefix of a tenant realm's name, {@code t-} by default
     * @param exportDestination where the tenant export goes: {@code s3://bucket/prefix} or {@code file:/dir}
     */
    public record Tenancy(boolean enabled, String issuerBaseUri, @DefaultValue("t-") String realmPrefix,
            String exportDestination) {

        public Tenancy {
            if (enabled && (isBlank(issuerBaseUri) || isBlank(exportDestination))) {
                throw new IllegalArgumentException(
                        "elioo.audit.tenancy.enabled needs elioo.audit.tenancy.issuer-base-uri and export-destination");
            }
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }
    }
}
