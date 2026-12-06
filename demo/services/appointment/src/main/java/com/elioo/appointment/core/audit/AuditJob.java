package com.elioo.appointment.core.audit;

import java.util.function.Function;

import reactor.util.context.Context;

/**
 * Names the job an audited write runs in, so its events carry {@code system:<job>} as the actor when
 * there is no caller (spec §5.1). The name lives in the Reactor context, where the subscriber of the
 * write reads it:
 *
 * <pre>{@code closeDay().contextWrite(AuditJob.named("nightly-close"))}</pre>
 */
public final class AuditJob {

    /** The Reactor context key the job name is stored under. */
    static final String KEY = "elioo.audit.job";

    private AuditJob() {
    }

    /** For {@code contextWrite}: the work below it runs as the job {@code job}. */
    public static Function<Context, Context> named(String job) {
        if (job == null || job.isBlank()) {
            throw new IllegalArgumentException("An audit job has a name");
        }
        return context -> context.put(KEY, job);
    }
}
