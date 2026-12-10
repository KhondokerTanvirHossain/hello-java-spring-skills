package com.elioo.tenants.lifecycle;

import java.util.List;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.messaging.MigrationReport;
import com.elioo.tenants.messaging.MigrationReports;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStatus;

/**
 * Provisioning step "activate" (T§5.6 step 5): moves the tenant to {@code active}, which publishes it as such. A tenant that
 * is active already (a crash after the move) is left as it is. A failed report that arrived after the migrate step was
 * done, for a service and context the tenant uses and from the migrate step's last attempt, stops the activation: the
 * listener suspends only an active tenant, so this is where such a report is not lost.
 */
public class ActivateStep implements LifecycleStep {

    static final String ACTOR = "system:registry";

    private final TenantChange change;
    private final StepStore steps;
    private final MigrationReports reports;
    private final RegistryProperties settings;

    public ActivateStep(TenantChange change, StepStore steps, MigrationReports reports, RegistryProperties settings) {
        this.change = change;
        this.steps = steps;
        this.reports = reports;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "activate";
    }

    @Override
    public Process process() {
        return Process.PROVISION;
    }

    @Override
    public StepResult run(Tenant tenant, StepRun run) {
        if (tenant.status() != TenantStatus.ACTIVE) {
            failOnStoredFailure(tenant);
            change.moveTo(tenant.id(), TenantStatus.ACTIVE, null, ACTOR);
        }
        return new StepResult.Done(null);
    }

    private void failOnStoredFailure(Tenant tenant) {
        StepRow migrate = steps.of(tenant.id()).stream()
                .filter(row -> row.process() == Process.PROVISION && row.step().equals("migrate")).findFirst().orElse(null);
        if (migrate == null || migrate.attemptStartedAt() == null) {
            return;
        }
        List<String> expected = MigrateStep.expected(tenant, settings);
        for (MigrationReport report : reports.of(tenant.id())) {
            if (report.failed() && !report.at().isBefore(migrate.attemptStartedAt())
                    && expected.contains(report.service() + "/" + report.context())) {
                throw new StepFailedException("migration failed: " + report.service() + "/" + report.context() + ": " + report.error());
            }
        }
    }
}
