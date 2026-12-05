package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.common.errors.InterruptException;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.support.SendResult;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;

/**
 * Sends the outbox to Kafka (P50, spec §5.3). One round at a time, every
 * {@code elioo.messaging.relay.interval} after the last one ended:
 * <ol>
 *   <li>{@link RelayLock#holdOrTry()}: an instance that does not hold the lock does nothing more;</li>
 *   <li>read up to {@code batch-size} unpublished rows in {@code seq} order, with no transaction;</li>
 *   <li>issue every send in that order without waiting for each acknowledgement, then wait until
 *       every send issued has settled (within {@code delivery.timeout.ms}, 30 s): a round never
 *       ends with a send of its own still pending. The first failure is counted and logged. A send
 *       Kafka refuses at once (no metadata within {@code max.block.ms}) stops the issuing: the rows
 *       after it would each wait as long. So a round with Kafka down ends within about 6 s while
 *       the producer knows no metadata, and within 35 s once it does;</li>
 *   <li>mark only the unbroken run of acknowledged rows from the start of the batch, in one short
 *       transaction. A row after a failure goes again next round, so a key's last record is
 *       always its newest version;</li>
 *   <li>at most every {@value #BACKLOG_REFRESH_SECONDS} s, count the backlog for its gauges.</li>
 * </ol>
 * A row Kafka keeps refusing (its topic missing, or this service not allowed to write it) holds up
 * every row behind it: that is the order's price. It is logged at WARN once, naming its topic, key,
 * event id and seq, then at DEBUG each round it fails again; once the rows go out again one INFO
 * line says so. {@code elioo.outbox.send.failures} counts every failure, and
 * {@code elioo.outbox.oldest.age} keeps rising (GUIDE §16, Publishing).
 * No transaction or pooled connection is held while Kafka is waited for. The rounds run on one
 * platform thread of the relay's own ({@value #THREAD_NAME}), never a request thread; the sends
 * are waited for at most {@value #ACKNOWLEDGEMENT_SECONDS} s in all, past Kafka's
 * {@code delivery.timeout.ms}.
 *
 * <p>Housekeeping runs on the same thread every {@code housekeeping-interval}, the first time at
 * start: it deletes the rows published longer than {@code retention} ago,
 * {@value #HOUSEKEEPING_CHUNK} at a time, and refreshes the backlog gauges when this instance led
 * its last round. Not started in a run
 * that republishes a topic.
 *
 * <p>{@link #stop} lets the round in flight finish, so every send it issued has settled and what it
 * sent is marked, then releases the lock. Only then may another instance lead: a send of this one
 * still pending could otherwise land after the next leader's newer events of the same key. A round
 * that has not ended after {@value #STOP_WAIT_SECONDS} s is interrupted and the lock is not
 * released: its session, and the lock with it, ends with the process. {@code messaging.properties}
 * gives the shutdown phase the time this needs ({@code spring.lifecycle.timeout-per-shutdown-phase}).
 */
@Slf4j
public final class OutboxRelay implements SmartLifecycle {

    /** The relay's thread, as thread dumps and logs show it. */
    public static final String THREAD_NAME = "elioo-outbox-relay";

    /** The most published rows one housekeeping statement deletes. */
    static final int HOUSEKEEPING_CHUNK = 10_000;

    /** {@code delivery.timeout.ms} (30 s) and a margin: Kafka fails a send by then. */
    static final long ACKNOWLEDGEMENT_SECONDS = 35;

    /**
     * How long a stop waits for the round in flight: the acknowledgement limit, plus the lock
     * check, the read and the marking.
     */
    static final long STOP_WAIT_SECONDS = 45;

    /** The least time between two backlog counts of a leader's rounds. */
    static final long BACKLOG_REFRESH_SECONDS = 10;
    private static final long BACKLOG_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(BACKLOG_REFRESH_SECONDS);
    private static final long ACKNOWLEDGEMENT_NANOS = TimeUnit.SECONDS.toNanos(ACKNOWLEDGEMENT_SECONDS);

    private static final RoundResult NOT_LEADER = new RoundResult(false, 0, 0, false);
    /** No row is stuck. */
    private static final long NONE = -1;

    private final OutboxStore store;
    private final RelayLock lock;
    private final OutboxSender sender;
    private final OutboxMetrics metrics;
    private final MessagingProperties.Relay settings;
    private final boolean republishing;
    private final Clock clock;
    private ScheduledExecutorService executor;
    /** Whether this instance led its last round: only then does housekeeping report the backlog. */
    private volatile boolean ledLastRound;
    /** When a leader round last counted the backlog, by {@link System#nanoTime()}. */
    private volatile long backlogCounted;
    /** The seq of the row whose send failed last, or {@link #NONE}: a stuck row logs WARN once, then DEBUG. */
    private long stuckSeq = NONE;
    /** Whether the last round failed: a failing round logs WARN once, then DEBUG until one works. */
    private boolean failing;

    public OutboxRelay(OutboxStore store, RelayLock lock, OutboxSender sender, OutboxMetrics metrics,
            MessagingProperties properties, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.lock = Objects.requireNonNull(lock, "lock");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.settings = properties.relay();
        this.republishing = properties.republishing();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.backlogCounted = System.nanoTime() - BACKLOG_REFRESH_NANOS;
    }

    /**
     * One round. Leadership is decided here, on the lock's answer, every round.
     *
     * @return what the round did
     * @throws org.springframework.dao.DataAccessException the database could not be reached
     */
    public RoundResult round() {
        boolean leads;
        try {
            leads = lock.holdOrTry();
        } catch (RuntimeException e) {
            ledLastRound = false;
            metrics.leader(false);
            throw e;
        }
        ledLastRound = leads;
        metrics.leader(leads);
        if (!leads) {
            return NOT_LEADER;
        }
        List<OutboxRow> rows = store.unpublished(settings.batchSize());
        List<CompletableFuture<SendResult<String, String>>> sends = issue(rows);
        // Every issued send is waited for, also after a failure: a round never ends with one pending.
        long deadline = System.nanoTime() + ACKNOWLEDGEMENT_NANOS;
        List<Long> acknowledged = new ArrayList<>(sends.size());
        boolean prefixEnded = false;
        boolean failed = false;
        boolean interrupted = false;
        for (int i = 0; i < sends.size(); i++) {
            OutboxRow row = rows.get(i);
            Throwable failure = null;
            try {
                sends.get(i).get(Math.max(deadline - System.nanoTime(), 0), TimeUnit.NANOSECONDS);
            } catch (ExecutionException e) {
                failure = e.getCause();
            } catch (TimeoutException e) {
                failure = e;
            } catch (InterruptedException e) {
                // A forced stop: what is acknowledged is still marked; the flag is set again after.
                interrupted = true;
                break;
            }
            if (prefixEnded) {
                continue;
            }
            if (failure == null) {
                acknowledged.add(row.seq());
            } else if (isInterruption(failure)) {
                // A forced stop reached Kafka's client: stopping, not a failed send.
                prefixEnded = true;
            } else {
                sendFailed(row, failure);
                prefixEnded = true;
                failed = true;
            }
        }
        store.markPublished(acknowledged);
        if (!prefixEnded && !interrupted) {
            sendsWork();
        }
        countBacklogWhenDue();
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return new RoundResult(true, rows.size(), acknowledged.size(), failed);
    }

    private static boolean isInterruption(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof InterruptException || cause instanceof InterruptedException) {
                return true;
            }
        }
        return Thread.currentThread().isInterrupted();
    }

    /** Counts the backlog for its gauges, at most every {@value #BACKLOG_REFRESH_SECONDS} s; a failed count is skipped. */
    private void countBacklogWhenDue() {
        long now = System.nanoTime();
        if (now - backlogCounted < BACKLOG_REFRESH_NANOS) {
            return;
        }
        backlogCounted = now;
        try {
            metrics.backlog(store.backlog());
        } catch (RuntimeException e) {
            log.debug("Counting the outbox backlog failed: {}", ErrorCodes.of(e));
        }
    }

    /** Issues the sends in order; stops after one Kafka refused at once. */
    private List<CompletableFuture<SendResult<String, String>>> issue(List<OutboxRow> rows) {
        List<CompletableFuture<SendResult<String, String>>> sends = new ArrayList<>(rows.size());
        for (OutboxRow row : rows) {
            CompletableFuture<SendResult<String, String>> send = sender.send(row);
            sends.add(send);
            if (send.isCompletedExceptionally()) {
                break;
            }
        }
        return sends;
    }

    /** Counts a failed send; logs WARN the first time a row fails, DEBUG while the same row keeps failing. */
    private void sendFailed(OutboxRow row, Throwable failure) {
        metrics.sendFailed();
        if (row.seq() == stuckSeq) {
            log.debug("Outbox send failed again: topic={} key={} eventId={} seq={} error={}",
                    row.topic(), row.key(), row.id(), row.seq(), OutboxSender.failureOf(failure));
            return;
        }
        stuckSeq = row.seq();
        log.warn("Outbox send failed, the round stops here and the next one sends it again:"
                        + " topic={} key={} eventId={} seq={} error={}; the rows after it wait until it goes",
                row.topic(), row.key(), row.id(), row.seq(), OutboxSender.failureOf(failure));
    }

    /** A round sent its whole batch: a row that was stuck has gone. */
    private void sendsWork() {
        if (stuckSeq != NONE) {
            stuckSeq = NONE;
            log.info("Outbox sends work again");
        }
    }

    /**
     * Deletes the rows published before {@code retention}, a chunk at a time, then refreshes the
     * backlog gauges when this instance led its last round (only the leader reports the backlog).
     *
     * @return how many rows were deleted
     */
    public long housekeeping() {
        Instant cutoff = clock.instant().minus(settings.retention());
        long total = 0;
        long deleted;
        do {
            deleted = store.deletePublishedBefore(cutoff, HOUSEKEEPING_CHUNK);
            total += deleted;
        } while (deleted >= HOUSEKEEPING_CHUNK);
        if (ledLastRound) {
            metrics.backlog(store.backlog());
        }
        return total;
    }

    /**
     * One scheduled round. Never throws, not even an {@link Error}: anything thrown would end the
     * schedule without a word, and the outbox would stop draining for good.
     */
    void roundOnce() {
        try {
            round();
            if (failing) {
                failing = false;
                log.info("Outbox relay rounds work again");
            }
        } catch (Throwable e) {
            if (failing) {
                log.debug("Outbox relay round failed again: {}", ErrorCodes.of(e));
            } else {
                failing = true;
                log.warn("Outbox relay round failed: {}; it tries again every {}", ErrorCodes.of(e),
                        settings.interval(), e);
            }
        }
    }

    /** One scheduled housekeeping run. Never throws: anything thrown would end the schedule. */
    void housekeepOnce() {
        try {
            log.debug("Published outbox rows deleted: {}", housekeeping());
        } catch (Throwable e) {
            log.warn("Outbox housekeeping failed: {}; the next run tries again", ErrorCodes.of(e), e);
        }
    }

    /** False in a run that republishes a topic: it writes the outbox, then exits. */
    @Override
    public boolean isAutoStartup() {
        return !republishing;
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name(THREAD_NAME).daemon(true).factory());
        executor.scheduleWithFixedDelay(this::roundOnce, 0, settings.interval().toMillis(), TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(this::housekeepOnce, 0, settings.housekeepingInterval().toMillis(),
                TimeUnit.MILLISECONDS);
    }

    /**
     * Ends the rounds and housekeeping once the run in flight has finished, every send it issued
     * settled, then releases the lock, so another instance leads on its next round. A round still
     * running after {@value #STOP_WAIT_SECONDS} s is interrupted and the lock is kept: a send of its
     * own may still be pending, and the lock's session ends with the process.
     */
    @Override
    public void stop() {
        ScheduledExecutorService running;
        synchronized (this) {
            running = executor;
            executor = null;
        }
        boolean finished = true;
        if (running != null) {
            running.shutdown();
            try {
                finished = running.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                finished = false;
                Thread.currentThread().interrupt();
            }
            if (!finished) {
                running.shutdownNow();
                log.warn("Outbox relay round still running after {} s at stop: interrupted, and the relay lock"
                        + " is kept until this process ends", STOP_WAIT_SECONDS);
            }
        }
        if (finished) {
            lock.release();
        }
        ledLastRound = false;
        metrics.leader(false);
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
