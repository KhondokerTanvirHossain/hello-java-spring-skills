package com.elioo.appointment.core.messaging;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.springframework.dao.DataAccessResourceFailureException;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.ValidationDepth;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The relay's leadership (P50, spec §5.3): only the instance holding the session-level advisory
 * lock {@code pg_try_advisory_lock(<lock id>)} relays. The lock lives on one connection of its own,
 * opened from the pool's own factory ({@code ConnectionPool#unwrap()}) and kept, never one of the
 * pool's: a pooled connection goes back to the pool between statements, and its lock with it. The
 * session is named {@code application_name} apart, so {@code pg_stat_activity} shows which it is.
 *
 * <p>Each round asks {@link #holdOrTry()} first. A held connection is checked with the server
 * ({@link ValidationDepth#REMOTE}) before the round counts as led: a session the server ended
 * ({@code pg_terminate_backend}, a restart) took its lock with it, and another instance may hold it
 * now. Such a connection is dropped and the lock tried again on a fresh one, so two instances never
 * both answer {@code true}. {@link #held()} is what the last {@link #holdOrTry()} found.
 *
 * <p>Every server round trip has a time limit ({@value #VALIDATE_SECONDS} s for the check,
 * {@value #STATEMENT_SECONDS} s for opening a connection and for a statement): a connection that
 * does not answer, half-open after a network fault, is dropped like an invalid one and this
 * instance does not lead, instead of waiting out the kernel's TCP timeout.
 *
 * <p>Calls run one at a time: {@link #holdOrTry()} and {@link #release()} may be called from any
 * thread and may overlap (a stop during a round), and each waits for the one before it, so there
 * is only ever one lock session and a release is never undone by a round already in flight.
 * Nothing here blocks: every step is a statement on the R2DBC connection.
 */
public final class RelayLock {

    static final long VALIDATE_SECONDS = 1;
    static final long STATEMENT_SECONDS = 2;
    private static final Duration VALIDATE_LIMIT = Duration.ofSeconds(VALIDATE_SECONDS);
    private static final Duration STATEMENT_LIMIT = Duration.ofSeconds(STATEMENT_SECONDS);

    private final ConnectionFactory unpooled;
    private final long lockId;
    private final String applicationName;
    /** Completes when the last call queued has ended; the next call starts after it. */
    private final AtomicReference<Mono<Void>> lastCall = new AtomicReference<>(Mono.empty());
    /** Read and written only inside a serialised call; volatile because calls may run on different threads. */
    private volatile Connection connection;
    private volatile boolean held;

    /**
     * @param unpooled        the pool's own factory, outside the pool
     * @param lockId          the advisory lock id ({@code MessagingProperties#lockId})
     * @param applicationName the lock session's {@code application_name},
     *                        {@code <service>-outbox-relay-lock}
     */
    public RelayLock(ConnectionFactory unpooled, long lockId, String applicationName) {
        this.unpooled = Objects.requireNonNull(unpooled, "unpooled");
        this.lockId = lockId;
        this.applicationName = Objects.requireNonNull(applicationName, "applicationName");
    }

    /**
     * Keeps the lock when this instance holds it on a live connection, else tries to take it.
     *
     * @return whether this instance leads this round; a database that cannot be reached or does
     *         not answer in time leaves it not leading, its connection dropped, and is emitted as
     *         {@link DataAccessResourceFailureException}
     */
    public Mono<Boolean> holdOrTry() {
        return serialised(this::holdOrTryNow);
    }

    /**
     * Gives the lock up and closes its connection, as the relay stops. A connection the server
     * already ended has nothing left to give up; one that does not answer is closed without it.
     */
    public Mono<Void> release() {
        return serialised(this::releaseNow);
    }

    /** Whether the last {@link #holdOrTry()} found this instance leading. */
    public boolean held() {
        return held;
    }

    /**
     * Runs {@code call} once every call queued before it has ended, whatever their outcome. Its
     * turn passes on only once both it and the call before it have ended: a call cancelled while
     * still queued never lets the next one run beside the one running.
     */
    private <T> Mono<T> serialised(Supplier<Mono<T>> call) {
        return Mono.defer(() -> {
            Sinks.Empty<Void> ended = Sinks.empty();
            Mono<Void> previous = lastCall.getAndSet(ended.asMono());
            return previous.then(Mono.defer(call))
                    .doFinally(signal -> previous.doFinally(previousEnded -> ended.tryEmitEmpty()).subscribe());
        });
    }

    private Mono<Boolean> holdOrTryNow() {
        Connection current = connection;
        Mono<Boolean> attempt;
        if (current == null) {
            attempt = onFreshConnection();
        } else {
            attempt = Mono.from(current.validate(ValidationDepth.REMOTE))
                    .timeout(VALIDATE_LIMIT)
                    .onErrorReturn(false)
                    .defaultIfEmpty(false)
                    .flatMap(valid -> {
                        if (!valid) {
                            drop();
                            return onFreshConnection();
                        }
                        return held ? Mono.just(true) : tryLock(current);
                    });
        }
        return attempt
                .doOnNext(leads -> held = leads)
                .onErrorMap(TimeoutException.class,
                        e -> new DataAccessResourceFailureException("The relay lock's connection did not answer", e))
                .onErrorMap(R2dbcException.class,
                        e -> new DataAccessResourceFailureException("The relay lock's connection failed", e))
                .doOnError(failure -> drop());
    }

    private Mono<Void> releaseNow() {
        Connection current = connection;
        boolean wasHeld = held;
        held = false;
        connection = null;
        if (current == null) {
            return Mono.empty();
        }
        Mono<Void> unlock = wasHeld ? select(current, "SELECT pg_advisory_unlock($1)", lockId).then() : Mono.empty();
        return unlock.onErrorComplete().then(close(current));
    }

    private Mono<Boolean> onFreshConnection() {
        return open().flatMap(fresh -> {
            connection = fresh;
            return select(fresh, "SELECT set_config('application_name', $1, false)", applicationName)
                    .then(tryLock(fresh));
        });
    }

    /**
     * A new connection, opened in a statement's time: a connect or handshake that hangs would hold
     * up every call queued behind this one. The opening goes on after a timeout (it is cached, not
     * cancelled), and a connection that arrives late is closed, never left open.
     */
    private Mono<Connection> open() {
        Mono<Connection> opening = Mono.<Connection>from(unpooled.create()).cache();
        return opening.timeout(STATEMENT_LIMIT)
                .doOnError(TimeoutException.class,
                        e -> opening.flatMap(RelayLock::close).onErrorComplete().subscribe());
    }

    private Mono<Boolean> tryLock(Connection on) {
        return select(on, "SELECT pg_try_advisory_lock($1)", lockId).map(Boolean.class::cast);
    }

    /**
     * Forgets the connection and closes it without waiting: one that does not answer must not hold
     * the round up. Its session, and any lock on it, ends when the server or the close ends it.
     */
    private void drop() {
        Connection dropped = connection;
        connection = null;
        held = false;
        if (dropped != null) {
            close(dropped).subscribe();
        }
    }

    /** Closes {@code closed}, at most for a statement's time; a close that fails changes nothing. */
    private static Mono<Void> close(Connection closed) {
        return Mono.from(closed.close()).timeout(STATEMENT_LIMIT).onErrorComplete();
    }

    /** One single-row, single-column statement on {@code on}, with one bound value, in time. */
    private static Mono<Object> select(Connection on, String sql, Object value) {
        return Mono.from(on.createStatement(sql).bind(0, value).execute())
                .flatMap(result -> Mono.from(result.map((row, metadata) -> row.get(0))))
                .timeout(STATEMENT_LIMIT);
    }
}
