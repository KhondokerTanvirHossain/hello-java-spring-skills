package com.elioo.tenants.tenant;

import java.time.Duration;
import java.time.Instant;

/**
 * What happens when a tenant leaves (R6).
 *
 * @param exportRequired    whether an export must be handed over before removal
 * @param graceDays         days after offboarding starts before removal
 * @param dataRetentionDays days the data is kept after offboarding starts, when longer than the grace period
 * @param auditRetention    what becomes of the audit streams
 */
public record OffboardingPolicy(boolean exportRequired, int graceDays, int dataRetentionDays,
        AuditRetention auditRetention) {

    /** Export required, 90 days of grace, no extra retention, the audit streams go with the data. */
    public static OffboardingPolicy defaults() {
        return new OffboardingPolicy(true, 90, 0, new AuditRetention(null));
    }

    /** When removal is due: the larger of the grace period and the retention after offboarding started. */
    public Instant removalDue(Instant offboardingStartedAt) {
        return offboardingStartedAt.plus(Duration.ofDays(Math.max(graceDays, dataRetentionDays)));
    }
}
