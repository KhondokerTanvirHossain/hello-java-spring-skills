package com.elioo.audit.retention;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.sql.DataSource;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.cli.RunModeRunner;
import com.elioo.audit.config.AuditServiceProperties;
import com.elioo.audit.console.ConsoleAuditor;

import lombok.extern.slf4j.Slf4j;

/**
 * The retention run mode ({@code --elioo.audit.retention-run}, GUIDE §17), a scheduled one-shot run as the
 * owner: the partitions ahead, the expired partitions dropped (audit ones leaving their chain anchors), then
 * {@code audit_dedupe} and {@code audit_quarantine} pruned. "Today" is the Clock bean's date in UTC. Exits 0
 * when every step is done; any failure ends the run, and the dispatcher exits 1 (a runtime user's credentials
 * fail at the first step, before anything is dropped). Only in that run mode: the service never holds it.
 *
 * <p>The run records itself in the {@code console} stream, as a {@link ConsoleAuditor.Action#RETENTION} row of
 * {@value #ACTOR}, after its work, since the row says what was removed: the date, the outcome ({@code done} or
 * {@code failed}), the partitions made and dropped, the anchors written and the rows pruned. A run that fails
 * part-way records what it dropped before the failure, then fails; a row that cannot be written fails the run.
 */
@Component
@ConditionalOnProperty(name = AuditApplication.RUN_MODE_PROPERTY, havingValue = "RETENTION")
@Slf4j
class RetentionRun implements RunModeRunner {

    /** The actor of the run's console row: the scheduled job, not a person. */
    static final String ACTOR = "system:retention";

    private final PartitionMaintenance maintenance;
    private final ConsoleAuditor auditor;
    private final Clock clock;

    RetentionRun(DataSource dataSource, PlatformTransactionManager transactionManager, AuditServiceProperties audit,
            ConsoleAuditor auditor, Clock clock) {
        this.maintenance = new PartitionMaintenance(dataSource, transactionManager,
                PartitionMaintenance.Settings.of(audit), clock);
        this.auditor = Objects.requireNonNull(auditor, "auditor");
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
        Map<String, String> query = new LinkedHashMap<>();
        query.put("date", today.toString());
        PartitionMaintenance.Drops drops = new PartitionMaintenance.Drops();
        try {
            query.put("partitionsCreated", String.join(",", maintenance.ensureAhead(today)));
            maintenance.dropExpired(today, drops);
            query.put("dedupePruned", String.valueOf(maintenance.pruneDedupe(now)));
            query.put("quarantinePruned", String.valueOf(maintenance.pruneQuarantine(now)));
        } catch (RuntimeException e) {
            try {
                record(query, drops, "failed");
            } catch (RuntimeException unrecorded) {
                e.addSuppressed(unrecorded);
            }
            throw e;
        }
        record(query, drops, "done");
        log.info("Retention run complete for {}", today);
        return 0;
    }

    private void record(Map<String, String> query, PartitionMaintenance.Drops drops, String outcome) {
        query.put("partitionsDropped", String.join(",", drops.partitions()));
        query.put("anchorsWritten", String.valueOf(drops.anchors()));
        query.put("outcome", outcome);
        auditor.record(ConsoleAuditor.Action.RETENTION, ACTOR, List.of(), null, query);
    }
}
