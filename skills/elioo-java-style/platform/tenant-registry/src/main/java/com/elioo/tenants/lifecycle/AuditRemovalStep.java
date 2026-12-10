package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.messaging.TenantCommand;
import com.elioo.tenants.messaging.TenantCommands;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.Tenant;

/**
 * Offboarding steps "delete-audit-with-data" and "delete-audit-after-retention" (R4, R6): ask the audit service to remove the
 * tenant's streams, and wait for its answer. The command is always sent, even for a tenant that was never published: the
 * audit service cannot be seen from here, its removal succeeds when there is nothing to remove, and its record of the removal
 * is what makes it drop later records for the slug. One of the two applies to a tenant, by its {@code auditRetention}, and the other
 * is skipped; with the audit service off, both are.
 *
 * <ul>
 *   <li>{@code with-data}: the first runs before the tenant is marked removed;</li>
 *   <li>a period such as {@code P2Y}: the second waits until that period has passed since {@code removedAt}, so the tenant's
 *       streams stay, readable by the platform auditor only, until then.</li>
 * </ul>
 */
public class AuditRemovalStep extends CommandStep {

    public static final String WITH_DATA = "delete-audit-with-data";
    public static final String AFTER_RETENTION = "delete-audit-after-retention";

    private final String name;

    /**
     * @param name {@link #WITH_DATA} or {@link #AFTER_RETENTION}
     */
    public AuditRemovalStep(String name, TenantCommands commands, CommandResultStore results, StepStore steps,
            RegistryProperties settings, TransactionTemplate tx, Clock clock) {
        super(commands, results, steps, settings, tx, clock);
        if (!WITH_DATA.equals(name) && !AFTER_RETENTION.equals(name)) {
            throw new IllegalArgumentException("not an audit removal step");
        }
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        boolean withData = tenant.offboarding().auditRetention().withData();
        if (!settings().audit().enabled()) {
            return new StepResult.Skipped("audit off");
        }
        if (withData != WITH_DATA.equals(name)) {
            return new StepResult.Skipped(withData ? "audit goes with the data" : "audit is kept for a period");
        }
        if (!withData) {
            Instant removedAt = tenant.removedAt() == null ? clock().instant() : tenant.removedAt();
            Instant due = removedAt.atOffset(ZoneOffset.UTC).plus(tenant.offboarding().auditRetention().period()).toInstant();
            if (clock().instant().isBefore(due)) {
                return new StepResult.Waiting(due, "waiting for the audit retention until " + due, run.detail());
            }
        }
        return exchange(tenant, run, TenantCommand.REMOVE_AUDIT, List.of("audit/audit"), "audit removal");
    }
}
