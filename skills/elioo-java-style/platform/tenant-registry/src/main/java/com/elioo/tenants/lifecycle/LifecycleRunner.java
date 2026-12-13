package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.scheduling.annotation.Scheduled;

import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantStore;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs each tenant's open process one step at a time, on one thread (one replica, R12). Steps are never retried
 * automatically: a failed step waits for {@link StepStore#retry}. A waiting step is looked at every poll.
 *
 * <p>The scheduled {@link #tick} and an API-triggered {@link #runDue} hold one lock, so two never run at once, and
 * every pass of either first sets a step left {@code running} back to {@code pending}: under the lock no step of this
 * process is running, so such a row was left by a crash, or by a step whose outcome could not be written (the
 * database was away for both writes). One replica only (R12): a second one would flip the steps the first is running.
 */
@Slf4j
public class LifecycleRunner {

    private final StepStore steps;
    private final TenantStore tenants;
    private final Map<String, LifecycleStep> byKey = new HashMap<>();
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    public LifecycleRunner(StepStore steps, TenantStore tenants, List<LifecycleStep> lifecycleSteps, Clock clock) {
        this.steps = steps;
        this.tenants = tenants;
        this.clock = clock;
        for (LifecycleStep step : lifecycleSteps) {
            if (byKey.put(key(step.process(), step.name()), step) != null) {
                throw new IllegalStateException("two steps are named " + step.name() + " in " + step.process().json());
            }
        }
    }

    /**
     * Refuses a start in which a step named in {@link Processes} has no bean: a process that stops at "no step is defined" is
     * found when the service starts, not when the first tenant reaches it.
     *
     * @throws IllegalStateException naming each missing step as {@code <process>/<step>}
     */
    public void requireEveryStep() {
        List<String> missing = new ArrayList<>();
        for (Process process : Process.values()) {
            for (String name : Processes.of(process)) {
                if (!byKey.containsKey(key(process, name))) {
                    missing.add(key(process, name));
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("no LifecycleStep bean for: " + String.join(", ", missing));
        }
    }

    private static String key(Process process, String name) {
        return process.json() + "/" + name;
    }

    /**
     * Before the first step of every pass (a tick or a runDue): a step left running runs again. Done under the lock and
     * never as a separate event, so it cannot flip a step this process has begun.
     */
    private void recoverRunning() {
        int count = steps.recoverRunning();
        if (count > 0) {
            log.info("{} step(s) left running (a stop, or an outcome that could not be written) are pending again", count);
        }
    }

    /** One pass: every tenant with an open process, oldest first, one step each. */
    @Scheduled(fixedDelayString = "${elioo.tenant-registry.step-poll}")
    void tick() {
        lock.lock();
        try {
            recoverRunning();
            for (String tenantId : steps.openTenants()) {
                try {
                    runNext(tenantId);
                } catch (RuntimeException e) {
                    log.warn("lifecycle: tenant {} could not be advanced: {}", tenantId, StepErrors.describe(e), stackTraceOf(e));
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** Runs the next step of the tenant's open process, if it is due; waits for a pass or a run in progress. */
    public void runDue(String tenantId) {
        lock.lock();
        try {
            recoverRunning();
            runNext(tenantId);
        } finally {
            lock.unlock();
        }
    }

    private void runNext(String tenantId) {
        for (Process process : Process.values()) {
            Optional<StepRow> current = steps.current(tenantId, process);
            if (current.isPresent()) {
                advance(tenantId, process, current.get());
                return;
            }
        }
    }

    private void advance(String tenantId, Process process, StepRow row) {
        Instant now = clock.instant();
        if (row.state() == StepState.FAILED || row.state() == StepState.RUNNING
                || (row.state() == StepState.WAITING && row.waitingUntil() != null && row.waitingUntil().isAfter(now))) {
            return;
        }
        Tenant tenant = tenants.get(tenantId);
        StepRun run = steps.begin(tenantId, process, row.step(), now);
        try {
            LifecycleStep step = byKey.get(key(process, row.step()));
            if (step == null) {
                throw new StepFailedException("no step is defined for " + row.step());
            }
            steps.finish(tenantId, process, row.step(), step.run(tenant, run), clock.instant());
        } catch (RuntimeException e) {
            String error = StepErrors.describe(e);
            log.warn("lifecycle: tenant {} step {} attempt {} failed: {}", tenantId, row.step(), run.attempt(), error, stackTraceOf(e));
            steps.fail(tenantId, process, row.step(), error, clock.instant());
        }
    }

    /**
     * The exception to log with a line, or null for a {@link StepFailedException}, whose reason the line already holds
     * (SLF4J drops a null last argument that has no placeholder). The row keeps only {@link StepErrors#describe}; the log
     * gets the stack trace of anything unexpected.
     */
    private static Throwable stackTraceOf(RuntimeException e) {
        return e instanceof StepFailedException ? null : e;
    }
}
