package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.analytics.core.migrate.NotMigrating;
import com.elioo.analytics.core.util.exception.ErrorCodes;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The pipeline's freshness (P52, R7): {@code elioo.analytics.raw.lag}, in seconds, one gauge per source database,
 * tagged {@code source} and {@code database}. It is the age of that database's heartbeat row in
 * {@code raw.appointment_cdc_heartbeat}: the connector updates the row every 30 seconds, so a lag that grows
 * means changes stopped arriving, whether or not any row changed at the source.
 *
 * <p>The database is read every {@code elioo.analytics.raw-lag-interval} (default 30 seconds), never when a scrape
 * asks; a scrape reads the last value. A read that fails sets every gauge to NaN (unknown) and logs one WARN line with
 * the error code.
 *
 * <p>The poll is {@code fixedRate} and does not block: it subscribes and returns, so it never waits behind
 * {@code ReportRefreshJob}, whose run holds a scheduler thread while it waits for the refresh (the service has a second
 * scheduler thread for this, {@code spring.task.scheduling.pool.size}). The read is bounded by
 * {@value #READ_TIMEOUT_SECONDS} seconds, so a hung connection cannot pile reads up.
 *
 * <p>With tenancy the heartbeat rows belong to the database, not to a tenant, and only the all-tenants marker reads
 * them: the read runs in a transaction whose first statement sets {@code app.tenant = '*'} (R11).
 */
@Component
@NotMigrating
@Slf4j
public class RawLagGauge {

    private static final long READ_TIMEOUT_SECONDS = 10;
    private static final String SET_ALL_TENANTS = "SELECT set_config('app.tenant', '*', true)";
    private static final String SOURCE = "appointment";
    private static final String SQL = """
            SELECT id, CAST(extract(epoch FROM (clock_timestamp() - beat_at)) AS double precision) AS lag
            FROM raw.appointment_cdc_heartbeat WHERE beat_at IS NOT NULL
            """;

    private final DatabaseClient databaseClient;
    private final TransactionalOperator transaction;
    private final boolean tenancy;
    private final MeterRegistry meters;
    private final Map<String, AtomicReference<Double>> lags = new ConcurrentHashMap<>();

    public RawLagGauge(DatabaseClient databaseClient, ReactiveTransactionManager transactionManager,
                       @Value("${elioo.tenancy.enabled:false}") boolean tenancy, MeterRegistry meters) {
        this.databaseClient = databaseClient;
        this.transaction = TransactionalOperator.create(transactionManager);
        this.tenancy = tenancy;
        this.meters = meters;
    }

    @Scheduled(fixedRateString = "${elioo.analytics.raw-lag-interval:PT30S}")
    void scheduledPoll() {
        poll().subscribe();
    }

    /** One read of every heartbeat row; completes empty, never with an error. */
    public Mono<Void> poll() {
        Flux<Map.Entry<String, Double>> heartbeats = databaseClient.sql(SQL)
                .map(row -> Map.entry(row.get("id", String.class), row.get("lag", Double.class)))
                .all();
        Flux<Map.Entry<String, Double>> read = tenancy
                ? transaction.transactional(databaseClient.sql(SET_ALL_TENANTS).fetch().all().thenMany(heartbeats))
                : heartbeats;
        return read.collectList()
                .timeout(Duration.ofSeconds(READ_TIMEOUT_SECONDS))
                .doOnNext(lags -> lags.forEach(lag -> holder(lag.getKey()).set(lag.getValue())))
                .then()
                .doOnError(e -> {
                    log.warn("Reading the raw lag failed: error={}", ErrorCodes.of(e));
                    lags.values().forEach(holder -> holder.set(Double.NaN));
                })
                .onErrorComplete();
    }

    private AtomicReference<Double> holder(String database) {
        return lags.computeIfAbsent(database, key -> {
            AtomicReference<Double> holder = new AtomicReference<>(Double.NaN);
            Gauge.builder("elioo.analytics.raw.lag", holder, AtomicReference::get)
                    .description("Seconds since the source database's heartbeat reached the raw tables")
                    .baseUnit("seconds")
                    .tag("source", SOURCE)
                    .tag("database", key)
                    .register(meters);
            return holder;
        });
    }
}
