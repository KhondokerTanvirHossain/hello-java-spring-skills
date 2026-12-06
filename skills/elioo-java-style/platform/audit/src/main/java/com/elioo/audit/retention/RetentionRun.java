package com.elioo.audit.retention;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import javax.sql.DataSource;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.cli.RunModeRunner;
import com.elioo.audit.config.AuditServiceProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * The retention run mode ({@code --elioo.audit.retention-run}, GUIDE §17), a scheduled one-shot run as the
 * owner: the partitions ahead, the expired partitions dropped (audit ones leaving their chain anchors), then
 * {@code audit_dedupe} and {@code audit_quarantine} pruned. "Today" is the Clock bean's date in UTC. Exits 0
 * when every step is done; any failure ends the run, and the dispatcher exits 1 (a runtime user's credentials
 * fail at the first step, before anything is dropped). Only in that run mode: the service never holds it.
 */
@Component
@ConditionalOnProperty(name = AuditApplication.RUN_MODE_PROPERTY, havingValue = "RETENTION")
@Slf4j
class RetentionRun implements RunModeRunner {

    private final PartitionMaintenance maintenance;
    private final Clock clock;

    RetentionRun(DataSource dataSource, PlatformTransactionManager transactionManager, AuditServiceProperties audit,
            Clock clock) {
        this.maintenance = new PartitionMaintenance(dataSource, transactionManager,
                PartitionMaintenance.Settings.of(audit), clock);
        this.clock = clock;
    }

    @Override
    public RunMode mode() {
        return RunMode.RETENTION;
    }

    @Override
    public int run(ApplicationArguments arguments) {
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        maintenance.ensureAhead(today);
        maintenance.dropExpired(today);
        maintenance.pruneDedupe(now);
        maintenance.pruneQuarantine(now);
        log.info("Retention run complete for {}", today);
        return 0;
    }
}
