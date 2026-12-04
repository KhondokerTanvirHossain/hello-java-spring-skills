package {{root}}.core.messaging;

import java.util.Objects;

import org.springframework.dao.DataAccessResourceFailureException;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.ValidationDepth;
import reactor.core.publisher.Mono;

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
 * <p>Nothing here blocks: every step is a statement on the R2DBC connection.
 */
public final class RelayLock {

    private final ConnectionFactory unpooled;
    private final long lockId;
    private final String applicationName;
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
     * @return whether this instance leads this round; a failure to reach the database leaves it
     *         not leading, its connection dropped, and is emitted as
     *         {@link DataAccessResourceFailureException}
     */
    public Mono<Boolean> holdOrTry() {
        return Mono.defer(() -> {
            Connection current = connection;
            if (current == null) {
                return onFreshConnection();
            }
            return Mono.from(current.validate(ValidationDepth.REMOTE))
                    .onErrorReturn(false)
                    .defaultIfEmpty(false)
                    .flatMap(valid -> {
                        if (!valid) {
                            return drop(current).then(onFreshConnection());
                        }
                        return held ? Mono.just(true) : tryLock(current);
                    });
        })
                .doOnNext(leads -> held = leads)
                .onErrorResume(failure -> Mono.defer(() -> {
                    held = false;
                    Connection current = connection;
                    return (current == null ? Mono.<Void>empty() : drop(current)).then(Mono.error(failure));
                }))
                .onErrorMap(R2dbcException.class,
                        e -> new DataAccessResourceFailureException("The relay lock's connection failed", e));
    }

    /**
     * Gives the lock up and closes its connection, as the relay stops. A connection the server
     * already ended has nothing left to give up.
     */
    public Mono<Void> release() {
        return Mono.defer(() -> {
            Connection current = connection;
            boolean wasHeld = held;
            held = false;
            if (current == null) {
                return Mono.empty();
            }
            connection = null;
            Mono<Void> unlock = wasHeld
                    ? select(current, "SELECT pg_advisory_unlock($1)", lockId).then()
                    : Mono.empty();
            return unlock.onErrorComplete().then(Mono.from(current.close()).onErrorComplete());
        });
    }

    /** Whether the last {@link #holdOrTry()} found this instance leading. */
    public boolean held() {
        return held;
    }

    private Mono<Boolean> onFreshConnection() {
        return Mono.from(unpooled.create()).flatMap(fresh -> {
            connection = fresh;
            return select(fresh, "SELECT set_config('application_name', $1, false)", applicationName)
                    .then(tryLock(fresh));
        });
    }

    private Mono<Boolean> tryLock(Connection on) {
        return select(on, "SELECT pg_try_advisory_lock($1)", lockId).map(Boolean.class::cast);
    }

    /** Closes {@code dropped} and forgets it; a close that fails changes nothing. */
    private Mono<Void> drop(Connection dropped) {
        return Mono.defer(() -> {
            if (connection == dropped) {
                connection = null;
            }
            held = false;
            return Mono.from(dropped.close()).onErrorComplete();
        });
    }

    /** One single-row, single-column statement on {@code on}, with one bound value. */
    private static Mono<Object> select(Connection on, String sql, Object value) {
        return Mono.from(on.createStatement(sql).bind(0, value).execute())
                .flatMap(result -> Mono.from(result.map((row, metadata) -> row.get(0))));
    }
}
