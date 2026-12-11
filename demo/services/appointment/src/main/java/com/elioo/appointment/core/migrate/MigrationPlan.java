package com.elioo.appointment.core.migrate;

/**
 * What a migrate run does (P51): one schema without tenancy ({@link SingleSchemaMigrationPlan}), every
 * tenant schema with it.
 */
public interface MigrationPlan {

    /** Applies everything that is due, logs one line per schema and a summary; 0 when nothing failed, else 1. */
    int deploy();

    /** Whether {@link #watch()} does anything: only a plan with tenants has anything to watch. */
    boolean watches();

    /** Stays up for new work until the context closes; only when {@link #watches()}. */
    void watch() throws InterruptedException;
}
