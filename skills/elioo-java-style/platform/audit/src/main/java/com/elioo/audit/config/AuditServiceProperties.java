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
 * @param retention         how long an audit row is kept, counted from its {@code occurred_at}: a period ({@code 7y},
 *                          {@code 180d}; months are {@code m}), at least {@value #AUDIT_RETENTION_FLOOR_DAYS} days and at
 *                          most {@value #AUDIT_RETENTION_CEILING_YEARS} years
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

    /** The shortest audit retention, in days: a year. A shorter one is a slip ({@code 7}, not {@code 7y}). */
    static final int AUDIT_RETENTION_FLOOR_DAYS = 365;
    /** The shortest activity retention, in days: the month before the current one is always kept whole. */
    static final int ACTIVITY_RETENTION_FLOOR_DAYS = 31;
    /**
     * The longest audit retention, in years. Every digest is object-locked in compliance mode for the retention, and
     * nobody can shorten that lock; no record-keeping rule asks for more than a lifetime, so a longer one is a slip
     * ({@code 700y}, a digit too many).
     */
    static final int AUDIT_RETENTION_CEILING_YEARS = 100;
    /**
     * The longest activity retention, in years. Activity records are an investigation's trail of user ids and client
     * addresses, kept 180 days by default; a need to keep what someone did for longer is the audit trail's, so a longer
     * one is a slip ({@code 180y}, {@code 180m}).
     */
    static final int ACTIVITY_RETENTION_CEILING_YEARS = 2;

    /**
     * Refuses the start when the audit retention is under its floor (the retention run would drop the regulator's
     * record, and verify would still say intact) or over its ceiling.
     */
    public AuditServiceProperties {
        requireWithin(retention, AUDIT_RETENTION_FLOOR_DAYS, AUDIT_RETENTION_CEILING_YEARS,
                "elioo.audit.retention (AUDIT_RETENTION)");
    }

    /**
     * Refuses {@code retention} when it can be shorter than {@code floorDays} or longer than {@code ceilingYears}, or
     * has a negative part. A period's shortest length is counted for the floor, a year as 365 days and a month as 28,
     * so {@code 1m} is under a 31-day floor; its longest for the ceiling, a year as 366 and a month as 31, against the
     * ceiling's years of 366 days, so {@code 100y} and {@code 1200m} meet a 100-year ceiling. Null is left to
     * {@code @NotNull}.
     *
     * @throws IllegalArgumentException naming {@code property} and the bound, never the rest of the configuration
     */
    static void requireWithin(Period retention, int floorDays, int ceilingYears, String property) {
        if (retention == null) {
            return;
        }
        long months = retention.toTotalMonths();
        long shortest = months / 12 * 365 + months % 12 * 28 + retention.getDays();
        long longest = months / 12 * 366 + months % 12 * 31 + retention.getDays();
        if (retention.isNegative() || shortest < floorDays) {
            throw new IllegalArgumentException(property + " is " + retention + ", under its floor of " + floorDays
                    + " days: give a period such as 7y or 180d (months are m)");
        }
        if (longest > ceilingYears * 366L) {
            throw new IllegalArgumentException(property + " is " + retention + ", over its ceiling of " + ceilingYears
                    + " years: give a period such as 7y or 180d (months are m)");
        }
    }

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
     * @param retention how long an activity record is kept: a period, as the audit retention ({@code 180d}, {@code 6m}
     *                  is six months), at least {@value AuditServiceProperties#ACTIVITY_RETENTION_FLOOR_DAYS} days
     *                  and at most {@value AuditServiceProperties#ACTIVITY_RETENTION_CEILING_YEARS} years
     */
    public record Activity(@NotBlank String topic, @NotNull Period retention) {

        /**
         * Refuses the start when the retention is under its floor (the retention run would drop last month's records)
         * or over its ceiling.
         */
        public Activity {
            requireWithin(retention, ACTIVITY_RETENTION_FLOOR_DAYS, ACTIVITY_RETENTION_CEILING_YEARS,
                    "elioo.activity.retention (ACTIVITY_RETENTION)");
        }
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
