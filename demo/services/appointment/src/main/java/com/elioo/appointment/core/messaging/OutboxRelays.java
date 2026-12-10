package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.appointment.core.config.DatabaseAliases;

import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The outbox relays of a service with several databases (P51, R9): each database holds its own
 * {@code platform.outbox_event}, so there is one {@link OutboxRelay} per database alias, each with
 * <ul>
 *   <li>an {@link OutboxStore} whose every statement runs on that database ({@link DatabaseAliases#runOn}), with no
 *       tenant, as the app login: the outbox's {@code service_jobs} policy lets it read, mark and delete every
 *       tenant's rows;</li>
 *   <li>a {@link RelayLock} on a session of that database ({@link DatabaseAliases#unpooled}: the factory under the
 *       alias's own pool), so each database's outbox is led by one instance at a time, whichever leads another's;</li>
 *   <li>meters tagged {@code database=<alias>} ({@link OutboxMetrics}).</li>
 * </ul>
 * Each relay keeps its own rounds and order; they start together and stop together, all at once, so a stop waits for
 * the slowest round in flight, not for their sum.
 */
public final class OutboxRelays implements SmartLifecycle, DisposableBean {

    private final Map<String, OutboxRelay> relays;

    /** @param relays each database's relay, by alias */
    public OutboxRelays(Map<String, OutboxRelay> relays) {
        this.relays = Collections.unmodifiableMap(new LinkedHashMap<>(relays));
    }

    /** One relay per alias of {@code databases}, as {@link OutboxRelays} describes it. */
    public static OutboxRelays perDatabase(DatabaseAliases databases, DatabaseClient db, TransactionalOperator tx,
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

    /** Stops every relay at once ({@link OutboxRelay#stop(Runnable)}); {@code callback} runs once all have stopped. */
    @Override
    public void stop(Runnable callback) {
        if (relays.isEmpty()) {
            callback.run();
            return;
        }
        AtomicInteger running = new AtomicInteger(relays.size());
        relays.values().forEach(relay -> relay.stop(() -> {
            if (running.decrementAndGet() == 0) {
                callback.run();
            }
        }));
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    @Override
    public boolean isRunning() {
        return relays.values().stream().anyMatch(OutboxRelay::isRunning);
    }

    @Override
    public void destroy() {
        relays.values().forEach(OutboxRelay::destroy);
    }

    /** An outbox store whose every statement runs on one database of several. */
    private static final class OnDatabase extends OutboxStore {

        private final DatabaseAliases databases;
        private final String alias;

        OnDatabase(DatabaseAliases databases, String alias, DatabaseClient db, TransactionalOperator tx,
                String outboxTable, Clock clock) {
            super(db, tx, outboxTable, clock);
            this.databases = Objects.requireNonNull(databases, "databases");
            this.alias = Objects.requireNonNull(alias, "alias");
        }

        /** The rows are read to their end on the database, then emitted: {@link DatabaseAliases#runOn} takes a Mono. */
        @Override
        public Flux<OutboxRow> unpublished(int limit) {
            return databases.runOn(alias, super.unpublished(limit).collectList()).flatMapMany(Flux::fromIterable);
        }

        @Override
        public Mono<Long> markPublished(List<Long> seqs) {
            return databases.runOn(alias, super.markPublished(seqs));
        }

        @Override
        public Mono<Long> deletePublishedBefore(Instant cutoff, int limit) {
            return databases.runOn(alias, super.deletePublishedBefore(cutoff, limit));
        }

        @Override
        public Mono<Backlog> backlog() {
            return databases.runOn(alias, super.backlog());
        }
    }
}
