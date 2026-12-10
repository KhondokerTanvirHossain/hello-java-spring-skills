package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * both recover the steps a crash left running before they run any step.
 */
@Slf4j
public class LifecycleRunner {

    private final StepStore steps;
    private final TenantStore tenants;
    private final Map<String, LifecycleStep> byKey = new HashMap<>();
    private final Clock clock;
    private final AtomicBoolean recovered = new AtomicBoolean();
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
     * Once, before the first step of the first pass (a tick or a runDue, whichever comes first): a step left running by a
     * crash runs again. Done under the lock and never as a separate event, so it cannot flip a step this process has
     * begun.
     */
    private void recoverOnce() {
        if (!recovered.get()) {
            int count = steps.recoverRunning();
            recovered.set(true);
            if (count > 0) {
                log.info("{} step(s) left running at the last stop are pending again", count);
            }
        }
    }

    /** One pass: every tenant with an open process, oldest first, one step each. */
    @Scheduled(fixedDelayString = "${elioo.tenant-registry.step-poll}")
    void tick() {
        lock.lock();
        try {
            recoverOnce();
            for (String tenantId : steps.openTenants()) {
                try {
                    runNext(tenantId);
                } catch (RuntimeException e) {
                    log.warn("lifecycle: tenant {} could not be advanced: {}", tenantId, StepErrors.describe(e));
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
            recoverOnce();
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
            log.warn("lifecycle: tenant {} step {} attempt {} failed: {}", tenantId, row.step(), run.attempt(), error);
            steps.fail(tenantId, process, row.step(), error, clock.instant());
        }
    }
}
