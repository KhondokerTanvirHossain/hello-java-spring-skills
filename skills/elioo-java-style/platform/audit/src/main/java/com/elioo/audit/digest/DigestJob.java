package com.elioo.audit.digest;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Writes the daily head digest (GUIDE §17): every {@code stream_head}, signed, to the digest destination,
 * at {@code elioo.audit.digest-cron}. Scheduled in the service run only; the console can also write one
 * now. Gauge {@code audit.digest.last-written}: the epoch second of the last digest this process wrote, 0
 * before its first (an alert on its age fires after a restart until the next digest, which is the point).
 */
@Slf4j
public class DigestJob {

    static final String LAST_WRITTEN = "audit.digest.last-written";

    private final JdbcClient db;
    private final DigestDestination destination;
    private final DigestSigner signer;
    private final Clock clock;
    private final AtomicLong lastWritten = new AtomicLong();

    public DigestJob(JdbcClient db, DigestDestination destination, DigestSigner signer, Clock clock,
            MeterRegistry registry) {
        this.db = Objects.requireNonNull(db, "db");
        this.destination = Objects.requireNonNull(destination, "destination");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.clock = Objects.requireNonNull(clock, "clock");
        Gauge.builder(LAST_WRITTEN, lastWritten, AtomicLong::get)
                .description("Epoch second of the last head digest this process wrote; 0 before the first")
                .baseUnit("seconds")
                .strongReference(true)
                .register(registry);
    }

    @Scheduled(cron = "${elioo.audit.digest-cron}", zone = "Etc/UTC")
    void scheduled() {
        run();
    }

    /**
     * Reads every stream's head, signs them and writes the digest.
     *
     * @throws IllegalStateException a digest was already written this second
     */
    public HeadDigest run() {
        List<HeadDigest.Head> heads = db.sql("SELECT stream, last_seq, last_hash FROM audit.stream_head ORDER BY stream")
                .query((rs, rowNum) -> new HeadDigest.Head(rs.getString("stream"), rs.getLong("last_seq"),
                        rs.getString("last_hash")))
                .list();
        HeadDigest digest = signer.sign(clock.instant(), heads);
        destination.write(digest);
        lastWritten.set(digest.createdAt().getEpochSecond());
        log.info("Head digest {} written: {} streams", digest.name(), heads.size());
        return digest;
    }
}
