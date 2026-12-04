package {{root}}.core.messaging;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

import javax.sql.DataSource;

import org.springframework.dao.DataAccessResourceFailureException;

import {{root}}.core.util.exception.ErrorCodes;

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
 */
@Slf4j
public final class RelayLock {

    /** Seconds {@code isValid} waits for the server's answer. */
    private static final int VALID_TIMEOUT_SECONDS = 1;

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
     * @throws DataAccessResourceFailureException the database could not be reached; this instance
     *         does not lead, and its connection is dropped
     */
    public synchronized boolean holdOrTry() {
        try {
            if (connection != null && !connection.isValid(VALID_TIMEOUT_SECONDS)) {
                drop();
            }
            if (connection == null) {
                connection = unpooled.getConnection();
                select(connection, "SELECT set_config('application_name', ?, false)", applicationName);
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
