package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.support.SendResult;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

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
 * No transaction or pooled connection is held while Kafka is waited for. The sends are issued on
 * the relay's own thread ({@value #THREAD_NAME}, a single daemon), never on an event loop: a send
 * may block for {@code max.block.ms}. The acknowledgements are read with {@code Mono.fromFuture},
 * so nothing blocks waiting for them.
 *
 * <p>Housekeeping runs in the same loop, after a round, every {@code housekeeping-interval} (the
 * first time at start): it deletes the rows published longer than {@code retention} ago,
 * {@value #HOUSEKEEPING_CHUNK} at a time, and refreshes the backlog gauges when this instance led
 * its last round. Not started in a run
 * that republishes a topic.
 *
 * <p>{@link #stop} lets the round in flight finish, so every send it issued has settled and what it
 * sent is marked, then releases the lock. Only then may another instance lead: a send of this one
 * still pending could otherwise land after the next leader's newer events of the same key. A round
 * that has not ended after {@value #STOP_WAIT_SECONDS} s is cancelled and the lock is not released:
 * its session, and the lock with it, ends with the process. {@code messaging.properties} gives the
 * shutdown phase the time this needs ({@code spring.lifecycle.timeout-per-shutdown-phase}).
 */
@Slf4j
public final class OutboxRelay implements SmartLifecycle, DisposableBean {

    /** The relay's thread, as thread dumps and logs show it. */
    public static final String THREAD_NAME = "elioo-outbox-relay";

    /** The most published rows one housekeeping statement deletes. */
    static final int HOUSEKEEPING_CHUNK = 10_000;

    /** {@code delivery.timeout.ms} (30 s) and a margin: Kafka fails a send by then. */
    static final Duration ACKNOWLEDGEMENT_LIMIT = Duration.ofSeconds(35);

    /**
     * How long a stop waits for the round in flight: the acknowledgement limit, plus the lock
     * check, the read and the marking.
     */
    static final long STOP_WAIT_SECONDS = 45;
    private static final Duration STOP_WAIT = Duration.ofSeconds(STOP_WAIT_SECONDS);

    /** The least time between two backlog counts of a leader's rounds. */
    static final long BACKLOG_REFRESH_SECONDS = 10;
    private static final long BACKLOG_REFRESH_NANOS = Duration.ofSeconds(BACKLOG_REFRESH_SECONDS).toNanos();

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
    private final Scheduler scheduler;
    private Disposable rounds;
    /** Ends the pause between rounds at once when the relay stops. */
    private Sinks.Empty<Void> stopRequested;
    /** Completes when the loop has ended. */
    private Sinks.Empty<Void> loopEnded;
    private volatile boolean stopping;
    /** When housekeeping is next due, by {@link System#nanoTime()}; read and written by the loop only. */
    private volatile long housekeepingDue;
    /** Whether this instance led its last round: only then does housekeeping report the backlog. */
    private volatile boolean ledLastRound;
    /** When a leader round last counted the backlog, by {@link System#nanoTime()}. */
    private volatile long backlogCounted;
    /** The seq of the row whose send failed last, or {@link #NONE}: a stuck row logs WARN once, then DEBUG. */
    private volatile long stuckSeq = NONE;
    /** Whether the last round failed: a failing round logs WARN once, then DEBUG until one works. */
    private volatile boolean failing;

    public OutboxRelay(OutboxStore store, RelayLock lock, OutboxSender sender, OutboxMetrics metrics,
            MessagingProperties properties, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.lock = Objects.requireNonNull(lock, "lock");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.settings = properties.relay();
        this.republishing = properties.republishing();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = Schedulers.newSingle(THREAD_NAME, true);
        this.backlogCounted = System.nanoTime() - BACKLOG_REFRESH_NANOS;
    }

    /**
     * One round. Leadership is decided here, on the lock's answer, every round.
     *
     * @return what the round did; errors when the database cannot be reached
     */
    public Mono<RoundResult> round() {
        return lock.holdOrTry()
                .doOnError(e -> {
                    ledLastRound = false;
                    metrics.leader(false);
                })
                .flatMap(leads -> {
                    ledLastRound = leads;
                    metrics.leader(leads);
                    return leads ? lead().flatMap(result -> countBacklogWhenDue().thenReturn(result))
                            : Mono.just(NOT_LEADER);
                });
    }

    /** Counts the backlog for its gauges, at most every {@value #BACKLOG_REFRESH_SECONDS} s; a failed count is skipped. */
    private Mono<Void> countBacklogWhenDue() {
        return Mono.defer(() -> {
            long now = System.nanoTime();
            if (now - backlogCounted < BACKLOG_REFRESH_NANOS) {
                return Mono.empty();
            }
            backlogCounted = now;
            return store.backlog()
                    .doOnNext(metrics::backlog)
                    .doOnError(e -> log.debug("Counting the outbox backlog failed: {}", ErrorCodes.of(e)))
                    .onErrorComplete()
                    .then();
        });
    }

    private Mono<RoundResult> lead() {
        return store.unpublished(settings.batchSize())
                .collectList()
                .publishOn(scheduler)
                .flatMap(rows -> settled(rows, issue(rows))
                        .publishOn(scheduler)
                        .flatMap(outcomes -> {
                            List<Long> prefix = acknowledgedPrefix(outcomes);
                            return store.markPublished(prefix)
                                    .thenReturn(new RoundResult(true, rows.size(), prefix.size(), prefix.size() < rows.size()));
                        }));
    }

    /** Issues the sends in order, on the relay's thread; stops after one Kafka refused at once. */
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

    /**
     * Every issued send's outcome, in order, once all have settled. Kafka settles each within
     * {@code delivery.timeout.ms}; one still pending at the acknowledgement limit counts as failed.
     */
    private Mono<List<Acknowledgement>> settled(List<OutboxRow> rows,
            List<CompletableFuture<SendResult<String, String>>> sends) {
        long deadline = System.nanoTime() + ACKNOWLEDGEMENT_LIMIT.toNanos();
        return Flux.range(0, sends.size())
                .concatMap(i -> Mono.defer(() -> Mono.fromFuture(sends.get(i), true)
                                .timeout(untilDeadline(deadline), scheduler))
                        .then(Mono.just(new Acknowledgement(rows.get(i), null)))
                        .onErrorResume(e -> Mono.just(new Acknowledgement(rows.get(i), e))))
                .collectList();
    }

    private static Duration untilDeadline(long deadline) {
        return Duration.ofNanos(Math.max(deadline - System.nanoTime(), 1_000_000));
    }

    /**
     * The seqs acknowledged in an unbroken run from the first send. The first failure is counted
     * and logged; what follows it is not marked, whatever its outcome.
     */
    private List<Long> acknowledgedPrefix(List<Acknowledgement> outcomes) {
        List<Long> prefix = new ArrayList<>(outcomes.size());
        for (Acknowledgement outcome : outcomes) {
            if (outcome.failure() != null) {
                sendFailed(outcome.row(), outcome.failure());
                break;
            }
            prefix.add(outcome.row().seq());
        }
        if (prefix.size() == outcomes.size()) {
            sendsWork();
        }
        return prefix;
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
    public Mono<Long> housekeeping() {
        return Mono.defer(() -> {
            Instant cutoff = clock.instant().minus(settings.retention());
            return store.deletePublishedBefore(cutoff, HOUSEKEEPING_CHUNK)
                    .expand(deleted -> deleted >= HOUSEKEEPING_CHUNK
                            ? store.deletePublishedBefore(cutoff, HOUSEKEEPING_CHUNK) : Mono.empty())
                    .reduce(0L, Long::sum)
                    .flatMap(deleted -> ledLastRound
                            ? store.backlog().doOnNext(metrics::backlog).thenReturn(deleted)
                            : Mono.just(deleted));
        });
    }

    /** One scheduled round; completes empty, never with an error: an error would end the rounds. */
    Mono<Void> roundOnce() {
        return round()
                .doOnNext(result -> roundWorked())
                .doOnError(this::roundFailed)
                .onErrorComplete()
                .then();
    }

    private void roundWorked() {
        if (failing) {
            failing = false;
            log.info("Outbox relay rounds work again");
        }
    }

    private void roundFailed(Throwable e) {
        if (failing) {
            log.debug("Outbox relay round failed again: {}", ErrorCodes.of(e));
            return;
        }
        failing = true;
        log.warn("Outbox relay round failed: {}; it tries again every {}", ErrorCodes.of(e), settings.interval(), e);
    }

    /** One turn of the loop: a round, then housekeeping when it is due. Never errors. */
    private Mono<Void> turn() {
        return roundOnce().then(Mono.defer(() -> {
            long now = System.nanoTime();
            if (now - housekeepingDue < 0) {
                return Mono.empty();
            }
            housekeepingDue = now + settings.housekeepingInterval().toNanos();
            return housekeepOnce();
        }));
    }

    /** One scheduled housekeeping run; completes empty, never with an error: an error would end the loop. */
    Mono<Void> housekeepOnce() {
        return housekeeping()
                .doOnNext(deleted -> log.debug("Published outbox rows deleted: {}", deleted))
                .doOnError(e -> log.warn("Outbox housekeeping failed: {}; the next run tries again",
                        ErrorCodes.of(e), e))
                .onErrorComplete()
                .then();
    }

    /** False in a run that republishes a topic: it writes the outbox, then exits. */
    @Override
    public boolean isAutoStartup() {
        return !republishing;
    }

    @Override
    public synchronized void start() {
        if (rounds != null) {
            return;
        }
        stopping = false;
        housekeepingDue = System.nanoTime();
        Sinks.Empty<Void> stop = Sinks.empty();
        Sinks.Empty<Void> ended = Sinks.empty();
        stopRequested = stop;
        loopEnded = ended;
        rounds = Mono.defer(this::turn)
                .then(Mono.firstWithSignal(Mono.delay(settings.interval(), scheduler).then(), stop.asMono()))
                .repeat(() -> !stopping)
                .subscribeOn(scheduler)
                .doFinally(signal -> ended.tryEmitEmpty())
                .subscribe();
    }

    /**
     * Ends the loop once the round in flight has finished, every send it issued settled, then
     * releases the lock, so another instance leads on its next round; {@code callback} runs after.
     * A round still running after {@value #STOP_WAIT_SECONDS} s is cancelled and the lock is kept:
     * a send of its own may still be pending, and the lock's session ends with the process.
     */
    @Override
    public void stop(Runnable callback) {
        Disposable running;
        Mono<Void> ended;
        synchronized (this) {
            running = rounds;
            ended = running == null ? Mono.empty() : loopEnded.asMono();
            if (running != null) {
                stopping = true;
                stopRequested.tryEmitEmpty();
            }
            rounds = null;
        }
        ended.then(Mono.just(true))
                .timeout(STOP_WAIT, Mono.just(false))
                .flatMap(finished -> {
                    if (finished) {
                        return lock.release().onErrorComplete();
                    }
                    running.dispose();
                    log.warn("Outbox relay round still running after {} s at stop: cancelled, and the relay lock"
                            + " is kept until this process ends", STOP_WAIT_SECONDS);
                    return Mono.empty();
                })
                .doFinally(signal -> {
                    ledLastRound = false;
                    metrics.leader(false);
                    callback.run();
                })
                .subscribe();
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    @Override
    public synchronized boolean isRunning() {
        return rounds != null;
    }

    @Override
    public void destroy() {
        scheduler.dispose();
    }

    /** One send's outcome: {@code failure} is null when Kafka acknowledged it. */
    private record Acknowledgement(OutboxRow row, Throwable failure) {
    }
}
