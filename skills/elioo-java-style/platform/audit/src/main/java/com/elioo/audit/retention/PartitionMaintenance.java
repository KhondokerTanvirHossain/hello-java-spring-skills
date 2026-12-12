package com.elioo.audit.retention;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.audit.config.AuditServiceProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * The monthly partitions of {@code audit_event} and {@code activity_record}, and the pruning of
 * {@code audit_dedupe} and {@code audit_quarantine} (GUIDE §17). Run by the retention run mode only, on the
 * owner's DataSource: the runtime user can neither make partitions nor drop or delete anything. Days and months
 * are counted in UTC from the {@code today} and {@code now} given, which the caller reads from the Clock bean.
 * Each step logs one INFO line with counts and partition names, never a row's values.
 *
 * <p>Dropping an {@code audit_event} partition keeps its chains checkable: in the same transaction as the
 * {@code DROP}, every row of the partition whose successor {@code (stream, seq + 1)} is not in that partition is
 * copied to {@code chain_anchor}. That is each stream's last row there (which a later row, a stream head or a
 * digest may name), and the row before every late row that landed in another month (Review Focus 4): the
 * verifier then bridges each gap from the anchor at {@code seq − 1}.
 *
 * <p>Plain {@code DROP}, never detach-then-drop. Both take an ACCESS EXCLUSIVE lock on the parent table (a
 * plain {@code DETACH} does; {@code DETACH CONCURRENTLY} cannot run inside a transaction, so it cannot share
 * one with the anchor copy). Detaching first would only add a second transaction, and a run that stopped
 * between the two would leave rows hidden from verification with no anchor in their place. The lock is taken
 * first, on the parent, before the anchor copy: no row can land in the partition between the copy and the drop,
 * and no lock is ever upgraded (an upgrade can deadlock with an insert routed into that partition). It is held
 * for the anchor copy (one indexed pass over a months-old partition) and the drop, and waited for at most
 * {@link #LOCK_TIMEOUT}, so a long reader never queues every insert behind this run; a run that times out fails,
 * drops nothing more, and the next run tries again.
 */
@Slf4j
public class PartitionMaintenance {

    static final String AUDIT_EVENT = "audit.audit_event";
    static final String ACTIVITY_RECORD = "audit.activity_record";
    /** The longest a drop waits for its lock on the parent table, while new inserts queue behind it. */
    static final String LOCK_TIMEOUT = "10s";

    /**
     * Every partition of the parent but the default, schema-qualified and quoted, with its exclusive upper bound
     * read from the catalog. {@code pg_get_expr} prints the bound in the session's time zone and the cast reads
     * it back in the same one, so the instant is exact whatever that zone is. A bound with no literal upper value
     * ({@code MAXVALUE}) reads as null: never expired.
     */
    private static final String PARTITIONS = """
            SELECT format('%I.%I', n.nspname, c.relname) AS name,
                (regexp_match(pg_get_expr(c.relpartbound, c.oid), 'TO \\(''([^'']+)''\\)'))[1]::timestamptz
                    AS upper_bound
            FROM pg_inherits i
            JOIN pg_class c ON c.oid = i.inhrelid
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE i.inhparent = ?::regclass AND pg_get_expr(c.relpartbound, c.oid) <> 'DEFAULT'
            ORDER BY upper_bound, name""";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Settings settings;
    private final Clock clock;

    public PartitionMaintenance(DataSource dataSource, PlatformTransactionManager transactionManager, Settings settings,
            Clock clock) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * What the maintenance keeps, and for how long.
     *
     * @param auditRetention    an {@code audit_event} partition and an {@code audit_quarantine} row are kept this long
     * @param activityRetention an {@code activity_record} partition is kept this long, in whole days
     * @param dedupeRetention   an {@code audit_dedupe} row is kept this long
     * @param partitionsAhead   months beyond the current one that have their partition
     */
    public record Settings(Period auditRetention, Duration activityRetention, Duration dedupeRetention,
            int partitionsAhead) {

        public Settings {
            Objects.requireNonNull(auditRetention, "auditRetention");
            Objects.requireNonNull(activityRetention, "activityRetention");
            Objects.requireNonNull(dedupeRetention, "dedupeRetention");
            if (partitionsAhead < 0) {
                throw new IllegalArgumentException("partitionsAhead must not be negative, got " + partitionsAhead);
            }
        }

        /** The service's own settings: {@code elioo.audit.*} and {@code elioo.activity.retention}. */
        public static Settings of(AuditServiceProperties audit) {
            return new Settings(audit.retention(), audit.activity().retention(), audit.dedupeRetention(),
                    audit.partitionsAhead());
        }
    }

    /**
     * Makes the partition of {@code today}'s month and of the {@code partitionsAhead} months after it, on both
     * tables, moving any of those months' rows out of the default partition (audit.ensure_month_partitions).
     * Each table in one transaction whose lock waits end after {@link #LOCK_TIMEOUT}: making a partition locks
     * the parent, and a run that queued behind a long reader would queue every insert behind itself.
     *
     * @return the partitions made, schema-qualified; empty when every one existed
     */
    public List<String> ensureAhead(LocalDate today) {
        LocalDate firstMonth = today.withDayOfMonth(1);
        int months = settings.partitionsAhead() + 1;
        List<String> created = new ArrayList<>();
        for (String parent : List.of(AUDIT_EVENT, ACTIVITY_RECORD)) {
            Set<String> before = new HashSet<>(names(parent));
            transaction.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
                jdbc.queryForList("SELECT audit.ensure_month_partitions(?::regclass, ?, ?)", parent, firstMonth, months);
            });
            names(parent).stream().filter(name -> !before.contains(name)).forEach(created::add);
        }
        log.info("Partitions ensured for {} months from {}: {} created {}", months, firstMonth, created.size(), created);
        return List.copyOf(created);
    }

    /**
     * What a drop has done so far, filled in as it goes: a run that fails part-way still knows what it dropped, and
     * says so in its record.
     */
    public static final class Drops {

        private final List<String> partitions = new ArrayList<>();
        private long anchors;

        /** The partitions dropped, schema-qualified, oldest first per table. */
        public List<String> partitions() {
            return List.copyOf(partitions);
        }

        /** The chain anchors written for the dropped audit partitions. */
        public long anchors() {
            return anchors;
        }
    }

    /**
     * Drops every partition whose exclusive upper bound is at or before {@code today − retention} (midnight UTC):
     * every row it can hold is then older than the retention. {@code audit_event} partitions leave their anchors
     * first, in the same transaction; {@code activity_record} partitions have no chain and leave none. The default
     * partitions are never dropped.
     *
     * @return the partitions dropped, schema-qualified, oldest first per table
     */
    public List<String> dropExpired(LocalDate today) {
        Drops drops = new Drops();
        dropExpired(today, drops);
        return drops.partitions();
    }

    /**
     * {@link #dropExpired(LocalDate)}, recording each drop in {@code drops} as it commits.
     *
     * @param drops filled in as the partitions go; on a failure it holds what was dropped before it
     */
    public void dropExpired(LocalDate today, Drops drops) {
        Instant auditCutoff = startOf(today.minus(settings.auditRetention()));
        Instant activityCutoff = startOf(today.minusDays(settings.activityRetention().toDays()));
        try {
            for (String partition : expired(AUDIT_EVENT, auditCutoff)) {
                drops.anchors += Objects.requireNonNull(transaction.execute(status -> anchorAndDrop(partition)));
                drops.partitions.add(partition);
            }
            for (String partition : expired(ACTIVITY_RECORD, activityCutoff)) {
                transaction.executeWithoutResult(status -> drop(ACTIVITY_RECORD, partition));
                drops.partitions.add(partition);
            }
        } catch (RuntimeException e) {
            log.warn("Partition drop failed after {} dropped {} with {} chain anchors written", drops.partitions.size(),
                    drops.partitions, drops.anchors);
            throw e;
        }
        log.info("Expired partitions dropped (audit before {}, activity before {}): {} dropped {}, {} chain anchors"
                + " written", auditCutoff, activityCutoff, drops.partitions.size(), drops.partitions, drops.anchors);
    }

    /**
     * Deletes the {@code audit_dedupe} rows received more than {@code dedupeRetention} before {@code now}.
     *
     * @return the rows deleted
     */
    public int pruneDedupe(Instant now) {
        Instant cutoff = now.minus(settings.dedupeRetention());
        int pruned = jdbc.update("DELETE FROM audit.audit_dedupe WHERE received_at < ?", utc(cutoff));
        log.info("audit_dedupe pruned (received before {}): {} rows", cutoff, pruned);
        return pruned;
    }

    /**
     * Deletes the {@code audit_quarantine} rows put aside more than the audit retention before {@code now}: a
     * quarantined record is kept as long as the audit trail it failed to enter.
     *
     * @return the rows deleted
     */
    public int pruneQuarantine(Instant now) {
        Instant cutoff = utc(now).minus(settings.auditRetention()).toInstant();
        int pruned = jdbc.update("DELETE FROM audit.audit_quarantine WHERE quarantined_at < ?", utc(cutoff));
        log.info("audit_quarantine pruned (quarantined before {}): {} rows", cutoff, pruned);
        return pruned;
    }

    /** One transaction: the lock on the parent, the anchors, the drop. Returns the anchors written. */
    private int anchorAndDrop(String partition) {
        lockParent(AUDIT_EVENT);
        int anchors = jdbc.update("""
                INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at)
                SELECT e.stream, e.seq, e.hash, ? FROM %1$s e
                WHERE NOT EXISTS (SELECT 1 FROM %1$s n WHERE n.stream = e.stream AND n.seq = e.seq + 1)
                """.formatted(partition), utc(clock.instant()));
        jdbc.execute("DROP TABLE " + partition);
        return anchors;
    }

    private void drop(String parent, String partition) {
        lockParent(parent);
        jdbc.execute("DROP TABLE " + partition);
    }

    /** ACCESS EXCLUSIVE on the parent, the lock the drop needs anyway, taken first and waited for at most LOCK_TIMEOUT. */
    private void lockParent(String parent) {
        jdbc.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
        jdbc.execute("LOCK TABLE " + parent + " IN ACCESS EXCLUSIVE MODE");
    }

    /** The partitions of {@code parent} whose upper bound is at or before {@code cutoff}, oldest first. */
    private List<String> expired(String parent, Instant cutoff) {
        return partitions(parent).stream()
                .filter(partition -> partition.upperBound() != null && !partition.upperBound().isAfter(cutoff))
                .map(Partition::name)
                .toList();
    }

    private List<String> names(String parent) {
        return partitions(parent).stream().map(Partition::name).toList();
    }

    private List<Partition> partitions(String parent) {
        return jdbc.query(PARTITIONS, (rs, rowNum) -> {
            OffsetDateTime upper = rs.getObject("upper_bound", OffsetDateTime.class);
            return new Partition(rs.getString("name"), upper == null ? null : upper.toInstant());
        }, parent);
    }

    private static Instant startOf(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static OffsetDateTime utc(Instant time) {
        return OffsetDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    /** A partition, schema-qualified and quoted, and its exclusive upper bound; null when it has none. */
    private record Partition(String name, Instant upperBound) {
    }
}
