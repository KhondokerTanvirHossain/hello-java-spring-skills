package com.elioo.appointment.core.messaging;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import org.springframework.dao.DataAccessResourceFailureException;

import com.elioo.appointment.core.util.exception.ErrorCodes;

import lombok.extern.slf4j.Slf4j;

/**
 * The relay's leadership (P50, spec §5.3): only the instance holding the session-level advisory
 * lock {@code pg_try_advisory_lock(<lock id>)} relays. The lock lives on one connection of its own,
 * from a driver {@code DataSource} on the service's {@code spring.datasource.*} settings, kept open,
 * never one of Hikari's: a pooled connection goes back to the pool between statements, and its lock
 * with it. The session is named {@code application_name} apart, so {@code pg_stat_activity} shows
 * which it is.
 *
 * <p>Each round asks {@link #holdOrTry()} first. A held connection is checked with the server
 * ({@code isValid(1)}) before the round counts as led: a session the server ended
 * ({@code pg_terminate_backend}, a restart) took its lock with it, and another instance may hold it
 * now. Such a connection is dropped and the lock tried again on a fresh one, so two instances never
 * both answer {@code true}. {@link #held()} is what the last {@link #holdOrTry()} found.
 *
 * <p>Every server round trip has a time limit ({@value #OPEN_TIMEOUT_MILLIS} ms for opening a
 * connection, its connect, TLS and login; {@value #VALID_TIMEOUT_SECONDS} s for the check; a
 * {@value #NETWORK_TIMEOUT_MILLIS} ms network timeout for each statement and for the release): a
 * connection that does not answer, half-open after a network fault, is dropped like an invalid
 * one and this instance does not lead, instead of waiting out the kernel's TCP timeout. The open is
 * bounded here, not by the driver's settings, so it holds whatever {@code DataSource} is given: a
 * server that takes the TCP connection and never answers the login would otherwise hold the round,
 * and every call queued behind it, for good.
 *
 * <p>The server, too, finds a leader that vanished: the lock session sets TCP keepalives
 * ({@value #KEEPALIVE_IDLE_SECONDS} s idle, then {@value #KEEPALIVE_COUNT} probes
 * {@value #KEEPALIVE_INTERVAL_SECONDS} s apart) and a {@value #USER_TIMEOUT_MILLIS} ms
 * {@code tcp_user_timeout}, so a half-open connection of a leader whose host or network is gone ends
 * within 45 s, and its lock with it, instead of after the kernel's two hours. 45 s is above a
 * round's longest wait (35 s), and a live leader answers the probes whatever its round is doing.
 *
 * <p>Calls run one at a time: {@link #holdOrTry()} and {@link #release()} may be called from any
 * thread and may overlap (a stop during a round), and each waits for the one before it, so there
 * is only ever one lock session and a release is never undone by a round already in flight. As every
 * step has its limit, a release waits seconds at most, never for a database that does not answer.
 */
@Slf4j
public final class RelayLock {

    /** Milliseconds opening a connection (connect, TLS, login) may take. */
    static final int OPEN_TIMEOUT_MILLIS = 2000;
    /** Seconds {@code isValid} waits for the server's answer. */
    static final int VALID_TIMEOUT_SECONDS = 1;
    /** Milliseconds a lock statement, or the release, waits for the server's answer. */
    static final int NETWORK_TIMEOUT_MILLIS = 2000;
    /** Seconds the lock session may be idle before the server's first keepalive probe. */
    static final int KEEPALIVE_IDLE_SECONDS = 30;
    /** Seconds between two unanswered keepalive probes. */
    static final int KEEPALIVE_INTERVAL_SECONDS = 5;
    /** Unanswered probes after which the server ends the session. */
    static final int KEEPALIVE_COUNT = 3;
    /** Milliseconds data the server sent may stay unacknowledged before it ends the session. */
    static final int USER_TIMEOUT_MILLIS = 45_000;
    /** Names the session and sets its keepalives, in one round trip. */
    private static final String SESSION_SETTINGS = "SELECT set_config('application_name', ?, false),"
            + " set_config('tcp_keepalives_idle', '" + KEEPALIVE_IDLE_SECONDS + "', false),"
            + " set_config('tcp_keepalives_interval', '" + KEEPALIVE_INTERVAL_SECONDS + "', false),"
            + " set_config('tcp_keepalives_count', '" + KEEPALIVE_COUNT + "', false),"
            + " set_config('tcp_user_timeout', '" + USER_TIMEOUT_MILLIS + "', false)";

    private final DataSource unpooled;
    private final long lockId;
    private final String applicationName;
    private Connection connection;
    private volatile boolean held;

    /**
     * @param unpooled        a driver {@code DataSource}, outside the pool
     * @param lockId          the advisory lock id ({@code MessagingProperties#lockId})
     * @param applicationName the lock session's {@code application_name},
     *                        {@code <service>-outbox-relay-lock}
     */
    public RelayLock(DataSource unpooled, long lockId, String applicationName) {
        this.unpooled = Objects.requireNonNull(unpooled, "unpooled");
        this.lockId = lockId;
        this.applicationName = Objects.requireNonNull(applicationName, "applicationName");
    }

    /**
     * Keeps the lock when this instance holds it on a live connection, else tries to take it.
     *
     * @return whether this instance leads this round
     * @throws DataAccessResourceFailureException the database could not be reached or did not
     *         answer in time; this instance does not lead, and its connection is dropped
     */
    public synchronized boolean holdOrTry() {
        try {
            if (connection != null && !connection.isValid(VALID_TIMEOUT_SECONDS)) {
                drop();
            }
            if (connection == null) {
                connection = open();
                // The driver only arms a socket timeout; it runs nothing on the executor.
                connection.setNetworkTimeout(Runnable::run, NETWORK_TIMEOUT_MILLIS);
                select(connection, SESSION_SETTINGS, applicationName);
            }
            if (!held) {
                held = Boolean.TRUE.equals(select(connection, "SELECT pg_try_advisory_lock(?)", lockId));
            }
            return held;
        } catch (SQLException e) {
            drop();
            throw new DataAccessResourceFailureException("The relay lock's connection failed", e);
        }
    }

    /**
     * Gives the lock up and closes its connection, as the relay stops. A connection the server
     * already ended has nothing left to give up.
     */
    public synchronized void release() {
        Connection current = connection;
        boolean wasHeld = held;
        connection = null;
        held = false;
        if (current == null) {
            return;
        }
        try (current) {
            if (wasHeld) {
                select(current, "SELECT pg_advisory_unlock(?)", lockId);
            }
        } catch (SQLException e) {
            // The session is gone or going, and a session-level lock ends with its session.
            log.debug("Releasing the relay lock's connection failed: {}", ErrorCodes.of(e));
        }
    }

    /** Whether the last {@link #holdOrTry()} found this instance leading. */
    public boolean held() {
        return held;
    }

    /**
     * A new connection, opened in {@value #OPEN_TIMEOUT_MILLIS} ms on a thread of its own: a connect or
     * login that hangs would hold up this call and every one queued behind it. The opening goes on after
     * the time limit, and a connection that arrives late is closed, never left open.
     */
    private Connection open() throws SQLException {
        CompletableFuture<Connection> opening = new CompletableFuture<>();
        Thread.ofVirtual().name(applicationName + "-open").start(() -> {
            try {
                opening.complete(unpooled.getConnection());
            } catch (SQLException | RuntimeException e) {
                opening.completeExceptionally(e);
            }
        });
        try {
            return opening.get(OPEN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            opening.thenAccept(RelayLock::closeLate);
            throw new SQLTimeoutException("The relay lock's connection did not open in time", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            opening.thenAccept(RelayLock::closeLate);
            throw new SQLException("Opening the relay lock's connection was interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof SQLException failure) {
                throw failure;
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new SQLException("The relay lock's connection did not open", e.getCause());
        }
    }

    /** Closes a connection whose opening had already timed out. */
    private static void closeLate(Connection late) {
        try {
            late.close();
        } catch (SQLException e) {
            log.debug("Closing the relay lock's late connection failed: {}", ErrorCodes.of(e));
        }
    }

    /** Closes the connection and forgets it; a close that fails changes nothing. */
    private void drop() {
        Connection dropped = connection;
        connection = null;
        held = false;
        if (dropped == null) {
            return;
        }
        try {
            dropped.close();
        } catch (SQLException e) {
            log.debug("Closing the relay lock's dropped connection failed: {}", ErrorCodes.of(e));
        }
    }

    /** One single-row, single-column statement on {@code on}, with one bound value. */
    private static Object select(Connection on, String sql, Object value) throws SQLException {
        try (PreparedStatement statement = on.prepareStatement(sql)) {
            statement.setObject(1, value);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getObject(1) : null;
            }
        }
    }
}
