package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.appointment.core.config.DatabaseAliases;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The outbox relays of a service with several databases (P51, R9): each database holds its own
 * {@code platform.outbox_event}, so there is one {@link OutboxRelay} per database alias, each with
 * <ul>
 *   <li>an {@link OutboxStore} whose every statement runs on that database ({@link DatabaseAliases#runOn}), with no
 *       tenant, as the app login: the outbox's {@code service_jobs} policy lets it read, mark and delete every
 *       tenant's rows;</li>
 *   <li>a {@link RelayLock} on a session of that database ({@link DatabaseAliases#unpooled}: the alias's own JDBC URL
 *       and login), so each database's outbox is led by one instance at a time, whichever leads another's;</li>
 *   <li>meters tagged {@code database=<alias>} ({@link OutboxMetrics}).</li>
 * </ul>
 * Each relay keeps its own rounds and order; they start together and stop together, all at once, so a stop waits for
 * the slowest round in flight, not for their sum.
 */
public final class OutboxRelays implements SmartLifecycle {

    private final Map<String, OutboxRelay> relays;

    /** @param relays each database's relay, by alias */
    public OutboxRelays(Map<String, OutboxRelay> relays) {
        this.relays = Collections.unmodifiableMap(new LinkedHashMap<>(relays));
    }

    /** One relay per alias of {@code databases}, as {@link OutboxRelays} describes it. */
    public static OutboxRelays perDatabase(DatabaseAliases databases, JdbcClient db, TransactionTemplate tx,
            MessagingProperties properties, OutboxSender sender, MeterRegistry registry, Clock clock,
            String serviceName) {
        Map<String, OutboxRelay> relays = new LinkedHashMap<>();
        for (String alias : databases.aliases()) {
            OutboxStore store = new OnDatabase(databases, alias, db, tx, properties.outboxTable(), clock);
            RelayLock lock = new RelayLock(databases.unpooled(alias), properties.lockId(serviceName),
                    serviceName + MessagingConfig.LOCK_SESSION_SUFFIX);
            relays.put(alias, new OutboxRelay(store, lock, sender, new OutboxMetrics(registry, clock, alias),
                    properties, clock));
        }
        return new OutboxRelays(relays);
    }

    /** Each database's relay, by alias. */
    public Map<String, OutboxRelay> relays() {
        return relays;
    }

    /** False in a run that republishes a topic, as for each relay. */
    @Override
    public boolean isAutoStartup() {
        return relays.values().stream().allMatch(OutboxRelay::isAutoStartup);
    }

    @Override
    public void start() {
        relays.values().forEach(OutboxRelay::start);
    }

    /** Stops every relay at once ({@link OutboxRelay#stop}), and returns once all have stopped. */
    @Override
    public void stop() {
        List<Thread> stopping = new ArrayList<>();
        relays.values().forEach(relay -> stopping.add(Thread.ofVirtual().start(relay::stop)));
        for (Thread relay : stopping) {
            try {
                relay.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public boolean isRunning() {
        return relays.values().stream().anyMatch(OutboxRelay::isRunning);
    }

    /** An outbox store whose every statement runs on one database of several. */
    private static final class OnDatabase extends OutboxStore {

        private final DatabaseAliases databases;
        private final String alias;

        OnDatabase(DatabaseAliases databases, String alias, JdbcClient db, TransactionTemplate tx, String outboxTable,
                Clock clock) {
            super(db, tx, outboxTable, clock);
            this.databases = Objects.requireNonNull(databases, "databases");
            this.alias = Objects.requireNonNull(alias, "alias");
        }

        @Override
        public List<OutboxRow> unpublished(int limit) {
            return databases.runOn(alias, () -> super.unpublished(limit));
        }

        @Override
        public long markPublished(List<Long> seqs) {
            return databases.runOn(alias, () -> super.markPublished(seqs));
        }

        @Override
        public long deletePublishedBefore(Instant cutoff, int limit) {
            return databases.runOn(alias, () -> super.deletePublishedBefore(cutoff, limit));
        }

        @Override
        public Backlog backlog() {
            return databases.runOn(alias, super::backlog);
        }
    }
}
