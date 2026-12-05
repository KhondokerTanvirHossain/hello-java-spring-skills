package {{root}}.core.messaging;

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

import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.support.SendResult;

import {{root}}.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;

/**
 * Sends the outbox to Kafka (P50, spec §5.3). One round at a time, every
 * {@code elioo.messaging.relay.interval} after the last one ended:
 * <ol>
 *   <li>{@link RelayLock#holdOrTry()}: an instance that does not hold the lock does nothing more;</li>
 *   <li>read up to {@code batch-size} unpublished rows in {@code seq} order, with no transaction;</li>
 *   <li>issue every send in that order without waiting for each acknowledgement, then read the
 *       acknowledgements in order. The first failure is counted and logged, and the round stops
 *       there. A send Kafka refuses at once (no metadata within {@code max.block.ms}) stops the
 *       issuing too: the rows after it would each wait as long;</li>
 *   <li>mark only the unbroken run of acknowledged rows from the start of the batch, in one short
 *       transaction. A row after a failure goes again next round, so a key's last record is
 *       always its newest version.</li>
 * </ol>
 * No transaction or pooled connection is held while Kafka is waited for. The rounds run on one
 * platform thread of the relay's own ({@value #THREAD_NAME}), never a request thread; each
 * acknowledgement is waited for at most {@value #ACKNOWLEDGEMENT_SECONDS} s, past Kafka's
 * {@code delivery.timeout.ms}.
 *
 * <p>Housekeeping runs on the same thread every {@code housekeeping-interval}, the first time at
 * start: it deletes the rows published longer than {@code retention} ago,
 * {@value #HOUSEKEEPING_CHUNK} at a time, and refreshes the backlog gauges. Not started in a run
 * that republishes a topic.
 *
 * <p>{@link #stop} lets the round in flight finish, so what it sent is marked; it interrupts it
 * after {@value #STOP_WAIT_SECONDS} s. Then it releases the lock.
 */
@Slf4j
public final class OutboxRelay implements SmartLifecycle {

    /** The relay's thread, as thread dumps and logs show it. */
    public static final String THREAD_NAME = "elioo-outbox-relay";

    /** The most published rows one housekeeping statement deletes. */
    static final int HOUSEKEEPING_CHUNK = 10_000;

    /** {@code delivery.timeout.ms} (30 s) and a margin: Kafka fails a send by then. */
    static final long ACKNOWLEDGEMENT_SECONDS = 35;

    /** How long a stop waits for the round in flight to end, before it interrupts it, and again after. */
    static final long STOP_WAIT_SECONDS = 10;

    private static final RoundResult NOT_LEADER = new RoundResult(false, 0, 0, false);

    private final OutboxStore store;
    private final RelayLock lock;
    private final OutboxSender sender;
    private final OutboxMetrics metrics;
    private final MessagingProperties.Relay settings;
    private final boolean republishing;
    private final Clock clock;
    private ScheduledExecutorService executor;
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
            metrics.leader(false);
            throw e;
        }
        metrics.leader(leads);
        if (!leads) {
            return NOT_LEADER;
        }
        List<OutboxRow> rows = store.unpublished(settings.batchSize());
        List<CompletableFuture<SendResult<String, String>>> sends = issue(rows);
        List<Long> acknowledged = new ArrayList<>(sends.size());
        boolean failed = false;
        boolean interrupted = false;
        for (int i = 0; i < sends.size(); i++) {
            OutboxRow row = rows.get(i);
            try {
                sends.get(i).get(ACKNOWLEDGEMENT_SECONDS, TimeUnit.SECONDS);
                acknowledged.add(row.seq());
            } catch (ExecutionException e) {
                sendFailed(row, e.getCause());
                failed = true;
                break;
            } catch (TimeoutException e) {
                sendFailed(row, e);
                failed = true;
                break;
            } catch (InterruptedException e) {
                // Stopping: what is acknowledged is still marked; the flag is set again after.
                interrupted = true;
                break;
            }
        }
        store.markPublished(acknowledged);
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return new RoundResult(true, rows.size(), acknowledged.size(), failed);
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

    private void sendFailed(OutboxRow row, Throwable failure) {
        metrics.sendFailed();
        log.warn("Outbox send failed, the round stops here and the next one sends it again:"
                        + " topic={} key={} eventId={} seq={} error={}",
                row.topic(), row.key(), row.id(), row.seq(), OutboxSender.failureOf(failure));
    }

    /**
     * Deletes the rows published before {@code retention}, a chunk at a time, then refreshes the
     * backlog gauges.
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
        metrics.backlog(store.backlog());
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
     * Ends the rounds and housekeeping once the run in flight has finished, then releases the lock,
     * so another instance leads on its next round. A round still running after
     * {@value #STOP_WAIT_SECONDS} s is interrupted: what it has acknowledged is still marked.
     */
    @Override
    public void stop() {
        ScheduledExecutorService running;
        synchronized (this) {
            running = executor;
            executor = null;
        }
        if (running != null) {
            running.shutdown();
            try {
                if (!running.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                    running.shutdownNow();
                    running.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                running.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        lock.release();
        metrics.leader(false);
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
