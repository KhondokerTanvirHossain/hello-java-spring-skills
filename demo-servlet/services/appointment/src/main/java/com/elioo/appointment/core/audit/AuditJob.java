package com.elioo.appointment.core.audit;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Names the job an audited write runs in, so its events carry {@code system:<job>} as the actor when
 * there is no caller (spec §5.1). The name is a {@link ScopedValue}: it holds for the work and every
 * thread the work forks in a structured scope, and ends with it.
 *
 * <pre>{@code AuditJob.run("nightly-close", () -> closeService.closeDay());}</pre>
 */
public final class AuditJob {

    private static final ScopedValue<String> JOB = ScopedValue.newInstance();

    private AuditJob() {
    }

    /** Runs {@code work} as the job {@code job} and returns its result. */
    public static <T> T run(String job, Supplier<T> work) {
        if (job == null || job.isBlank()) {
            throw new IllegalArgumentException("An audit job has a name");
        }
        return ScopedValue.where(JOB, job).call(work::get);
    }

    /** The job the current work runs in, if any. */
    static Optional<String> current() {
        return JOB.isBound() ? Optional.of(JOB.get()) : Optional.empty();
    }
}
