package com.elioo.tenants.config;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.lifecycle.ActivateStep;
import com.elioo.tenants.lifecycle.AuditRemovalStep;
import com.elioo.tenants.lifecycle.ExportStep;
import com.elioo.tenants.lifecycle.GraceStep;
import com.elioo.tenants.lifecycle.HandoverStep;
import com.elioo.tenants.lifecycle.LifecycleRunner;
import com.elioo.tenants.lifecycle.LifecycleStep;
import com.elioo.tenants.lifecycle.MarkRemovedStep;
import com.elioo.tenants.lifecycle.MigrateStep;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.messaging.MigrationReports;
import com.elioo.tenants.messaging.TenantCommands;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantEvents;
import com.elioo.tenants.tenant.TenantStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * The step engine, in the service run only: the migrate run mode starts no scheduler and runs no step. The steps are
 * the {@link LifecycleStep} beans; the runner's sweep runs every {@code step-poll}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
@EnableScheduling
class LifecycleConfig {

    @Bean
    StepStore stepStore(JdbcClient jdbcClient, TransactionTemplate transactionTemplate, JsonMapper jsonMapper) {
        return new StepStore(jdbcClient, transactionTemplate, jsonMapper);
    }

    @Bean
    LifecycleRunner lifecycleRunner(StepStore stepStore, TenantStore tenantStore, ObjectProvider<LifecycleStep> lifecycleSteps, Clock clock) {
        LifecycleRunner runner = new LifecycleRunner(stepStore, tenantStore, lifecycleSteps.orderedStream().toList(), clock);
        // A step named in Processes with no bean would stop the first tenant that reaches it: the service does not start.
        runner.requireEveryStep();
        return runner;
    }

    @Bean
    MigrationReports migrationReports(JdbcClient jdbcClient) {
        return new MigrationReports(jdbcClient);
    }

    @Bean
    MigrateStep migrateStep(TenantEvents tenantEvents, MigrationReports migrationReports, RegistryProperties settings,
            TransactionTemplate transactionTemplate, Clock clock) {
        return new MigrateStep(tenantEvents, migrationReports, settings, transactionTemplate, clock);
    }

    @Bean
    ActivateStep activateStep(TenantChange tenantChange, StepStore stepStore, MigrationReports migrationReports,
            RegistryProperties settings) {
        return new ActivateStep(tenantChange, stepStore, migrationReports, settings);
    }

    @Bean
    ExportStep exportStep(TenantCommands tenantCommands, CommandResultStore commandResultStore, StepStore stepStore,
            RegistryProperties settings, TransactionTemplate transactionTemplate, Clock clock) {
        return new ExportStep(tenantCommands, commandResultStore, stepStore, settings, transactionTemplate, clock);
    }

    @Bean
    HandoverStep handoverStep(StepStore stepStore, RegistryProperties settings, Clock clock) {
        return new HandoverStep(stepStore, settings, clock);
    }

    @Bean
    GraceStep graceStep(StepStore stepStore, RegistryProperties settings, Clock clock) {
        return new GraceStep(stepStore, settings, clock);
    }

    @Bean
    AuditRemovalStep deleteAuditWithDataStep(TenantCommands tenantCommands, CommandResultStore commandResultStore,
            StepStore stepStore, RegistryProperties settings, TransactionTemplate transactionTemplate, Clock clock) {
        return new AuditRemovalStep(AuditRemovalStep.WITH_DATA, tenantCommands, commandResultStore, stepStore, settings,
                transactionTemplate, clock);
    }

    @Bean
    AuditRemovalStep deleteAuditAfterRetentionStep(TenantCommands tenantCommands, CommandResultStore commandResultStore,
            StepStore stepStore, RegistryProperties settings, TransactionTemplate transactionTemplate, Clock clock) {
        return new AuditRemovalStep(AuditRemovalStep.AFTER_RETENTION, tenantCommands, commandResultStore, stepStore, settings,
                transactionTemplate, clock);
    }

    @Bean
    MarkRemovedStep markRemovedStep(TenantChange tenantChange) {
        return new MarkRemovedStep(tenantChange);
    }
}
