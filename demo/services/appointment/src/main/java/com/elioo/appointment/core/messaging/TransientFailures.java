package com.elioo.appointment.core.messaging;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Which failures a consumer retries in place (spec §5.4): a database or other dependency that is
 * unavailable, backing off without limit while the partition pauses. Anything else is a poison
 * record: 3 attempts, then the dead-letter topic ({@link DeadLetters}).
 */
public final class TransientFailures {

    /** SQLSTATEs of a server going away: admin_shutdown, crash_shutdown, cannot_connect_now. */
    private static final Set<String> SERVER_GOING_AWAY = Set.of("57P01", "57P02", "57P03");

    private TransientFailures() {
    }

    /**
     * True when the cause chain holds a {@link TransientDataAccessException}, a
     * {@link DataAccessResourceFailureException}, a {@link CannotCreateTransactionException}, or an
     * {@link AppException} with {@code DATABASE_ERROR} or {@code DOWNSTREAM_UNAVAILABLE} (P38), or with
     * {@code TENANT_NOT_READY} (P51: the record's tenant is not in the tenant directory yet, or not placed
     * on a database this service holds; the partition waits until it is; a tenant the directory holds as
     * {@code removed} is refused before the listener runs, never retried); or a connection lost under the
     * transaction:
     * <ul>
     *   <li>an {@link SQLException} with an SQLSTATE of class {@code 08} (connection exception), as a commit
     *       on a dropped connection fails, or {@code 57P01} to {@code 57P03} (the server shutting down or
     *       starting up); a retry stores the record, or finds it stored;</li>
     *   <li>a {@link TransactionSystemException} whose application exception, the failure that started the
     *       rollback, is transient: a rollback on a cut connection fails too, and its exception replaces the
     *       outage in the cause chain.</li>
     * </ul>
     */
    public static boolean isTransient(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof TransientDataAccessException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof CannotCreateTransactionException) {
                return true;
            }
            if (cause instanceof SQLException sql && connectionLost(sql.getSQLState())) {
                return true;
            }
            if (cause instanceof TransactionSystemException rollback && rollback.getApplicationException() != null
                    && isTransient(rollback.getApplicationException())) {
                return true;
            }
            if (cause instanceof AppException app
                    && (app.getErrorCode() == ErrorCode.DATABASE_ERROR
                        || app.getErrorCode() == ErrorCode.DOWNSTREAM_UNAVAILABLE
                        || app.getErrorCode() == ErrorCode.TENANT_NOT_READY)) {
                return true;
            }
        }
        return false;
    }

    private static boolean connectionLost(String sqlState) {
        return sqlState != null && (sqlState.startsWith("08") || SERVER_GOING_AWAY.contains(sqlState));
    }
}
