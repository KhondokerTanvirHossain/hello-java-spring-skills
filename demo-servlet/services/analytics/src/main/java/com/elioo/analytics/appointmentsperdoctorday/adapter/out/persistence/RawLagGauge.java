package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.analytics.core.migrate.NotMigrating;
import com.elioo.analytics.core.util.exception.ErrorCodes;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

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
 * <p>The poll is {@code fixedRate}, not {@code fixedDelay}. Spring's {@code SimpleAsyncTaskScheduler} (the virtual-thread
 * scheduler Boot configures) runs every {@code fixedDelay} task on its one scheduler thread, "in order to provide
 * traditional fixed-delay semantics", but starts every {@code fixedRate} run on a new thread of its own. A
 * {@code fixedDelay} poll would queue behind {@code ReportRefreshJob}, which is one, and a long refresh would leave the
 * gauge stale. Runs of the poll may overlap only if one hangs, and the read is bounded by a query timeout
 * ({@value #QUERY_TIMEOUT_SECONDS} seconds), so a hung connection cannot pile up threads.
 *
 * <p>With tenancy the heartbeat rows belong to the database, not to a tenant, and only the all-tenants marker reads
 * them: the read runs in a transaction whose first statement sets {@code app.tenant = '*'} (R11).
 */
@Component
@NotMigrating
@Slf4j
public class RawLagGauge {

    private static final int QUERY_TIMEOUT_SECONDS = 10;
    private static final String SET_ALL_TENANTS = "SELECT set_config('app.tenant', '*', true)";
    private static final String SOURCE = "appointment";
    private static final String SQL = """
            SELECT id, CAST(extract(epoch FROM (clock_timestamp() - beat_at)) AS double precision) AS lag
            FROM raw.appointment_cdc_heartbeat WHERE beat_at IS NOT NULL
            """;

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transaction;
    private final boolean tenancy;
    private final MeterRegistry meters;
    private final Map<String, AtomicReference<Double>> lags = new ConcurrentHashMap<>();

    public RawLagGauge(JdbcClient jdbcClient, PlatformTransactionManager transactionManager,
                       @Value("${elioo.tenancy.enabled:false}") boolean tenancy, MeterRegistry meters) {
        this.jdbcClient = jdbcClient;
        this.transaction = new TransactionTemplate(transactionManager);
        this.tenancy = tenancy;
        this.meters = meters;
    }

    @Scheduled(fixedRateString = "${elioo.analytics.raw-lag-interval:PT30S}")
    void scheduledPoll() {
        poll();
    }

    /** One read of every heartbeat row; never throws. */
    public void poll() {
        try {
            List<Map.Entry<String, Double>> heartbeats = tenancy ? transaction.execute(status -> {
                jdbcClient.sql(SET_ALL_TENANTS).withQueryTimeout(QUERY_TIMEOUT_SECONDS).query(String.class).optional();
                return read();
            }) : read();
            heartbeats.forEach(lag -> holder(lag.getKey()).set(lag.getValue()));
        } catch (RuntimeException e) {
            log.warn("Reading the raw lag failed: error={}", ErrorCodes.of(e));
            lags.values().forEach(holder -> holder.set(Double.NaN));
        }
    }

    private List<Map.Entry<String, Double>> read() {
        return jdbcClient.sql(SQL)
                .withQueryTimeout(QUERY_TIMEOUT_SECONDS)
                .query((rs, rowNum) -> Map.entry(rs.getString("id"), rs.getDouble("lag")))
                .list();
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
