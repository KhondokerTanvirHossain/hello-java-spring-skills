package com.elioo.appointment.core.migrate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.ObjectProvider;

/** Every {@link MigrationStep} bean, called in {@code @Order} order; with none, a no-op (R19). */
public final class MigrationSteps {

    private final ObjectProvider<MigrationStep> steps;

    public MigrationSteps(ObjectProvider<MigrationStep> steps) {
        this.steps = Objects.requireNonNull(steps, "steps");
    }

    public void afterDatabase(Connection migrator, String alias) throws SQLException {
        for (MigrationStep step : ordered()) {
            step.afterDatabase(migrator, alias);
        }
    }

    public void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException {
        for (MigrationStep step : ordered()) {
            step.afterTenantSchema(migrator, tenantId, schema);
        }
    }

    private List<MigrationStep> ordered() {
        return steps.orderedStream().toList();
    }
}
