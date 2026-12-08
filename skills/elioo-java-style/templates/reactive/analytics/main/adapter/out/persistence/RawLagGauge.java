package {{root}}.{{feature}}.adapter.out.persistence;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import {{root}}.core.util.exception.ErrorCodes;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The pipeline's freshness (P52, R7): {@code elioo.analytics.raw.lag}, in seconds, one gauge per source database,
 * tagged {@code source} and {@code database}. It is the age of that database's heartbeat row in
 * {@code raw.{{source_context}}_cdc_heartbeat}: the connector updates the row every 30 seconds, so a lag that grows
 * means changes stopped arriving, whether or not any row changed at the source.
 *
 * <p>The database is read every 30 seconds, never when a scrape asks; a scrape reads the last value. A read that
 * fails sets every gauge to NaN (unknown) and logs one WARN line with the error code.
 */
@Component
@Slf4j
public class RawLagGauge {

    private static final String SOURCE = "{{source_service}}";
    private static final String SQL = """
            SELECT id, CAST(extract(epoch FROM (clock_timestamp() - beat_at)) AS double precision) AS lag
            FROM raw.{{source_context}}_cdc_heartbeat WHERE beat_at IS NOT NULL
            """;

    private final DatabaseClient databaseClient;
    private final MeterRegistry meters;
    private final Map<String, AtomicReference<Double>> lags = new ConcurrentHashMap<>();

    public RawLagGauge(DatabaseClient databaseClient, MeterRegistry meters) {
        this.databaseClient = databaseClient;
        this.meters = meters;
    }

    @Scheduled(fixedDelay = 30_000)
    void scheduledPoll() {
        poll().subscribe();
    }

    /** One read of every heartbeat row; completes empty, never with an error. */
    public Mono<Void> poll() {
        return databaseClient.sql(SQL)
                .map(row -> Map.entry(row.get("id", String.class), row.get("lag", Double.class)))
                .all()
                .doOnNext(lag -> holder(lag.getKey()).set(lag.getValue()))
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
