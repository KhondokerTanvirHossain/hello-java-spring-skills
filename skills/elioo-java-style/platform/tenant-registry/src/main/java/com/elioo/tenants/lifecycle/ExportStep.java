package com.elioo.tenants.lifecycle;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.messaging.TenantCommand;
import com.elioo.tenants.messaging.TenantCommands;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.Tenant;

/**
 * Offboarding step "export" (T§5.6, R4, R5): asks every service that holds the tenant, and the audit service when it keeps
 * tenant streams, for an export of the tenant's data. Each attempt sends one command; the step waits for an answer from each
 * service of each context the tenant has, and from {@code audit/audit}. Without a required export, or for a tenant no service
 * ever heard of, there is nothing to ask.
 */
public class ExportStep extends CommandStep {

    public ExportStep(TenantCommands commands, CommandResultStore results, StepStore steps, RegistryProperties settings,
            TransactionTemplate tx, Clock clock) {
        super(commands, results, steps, settings, tx, clock);
    }

    @Override
    public String name() {
        return "export";
    }

    @Override
    public Process process() {
        return Process.OFFBOARD;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (!tenant.offboarding().exportRequired()) {
            return new StepResult.Skipped("export not required");
        }
        if (neverReachedItsServices(tenant)) {
            return new StepResult.Skipped("no service has the tenant: it was never published");
        }
        List<String> expected = new ArrayList<>(MigrateStep.expected(tenant, settings()));
        if (settings().audit().enabled()) {
            expected.add("audit/audit");
        }
        if (expected.isEmpty()) {
            return new StepResult.Skipped("no service holds the tenant");
        }
        return exchange(tenant, run, TenantCommand.EXPORT, expected, "export");
    }
}
