package com.elioo.audit.core.messaging;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import com.elioo.audit.core.util.exception.AppException;
import com.elioo.audit.core.validation.ErrorCode;

/**
 * Which failures a consumer retries in place (spec §5.4): a database or other dependency that is
 * unavailable, backing off without limit while the partition pauses. Anything else is a poison
 * record: a few attempts, then {@code audit_quarantine} (GUIDE §17).
 */
public final class TransientFailures {

    private TransientFailures() {
    }

    /**
     * True when the cause chain holds a {@link TransientDataAccessException}, a
     * {@link DataAccessResourceFailureException}, a {@link CannotCreateTransactionException}, or an
     * {@link AppException} with {@code DATABASE_ERROR} or {@code DOWNSTREAM_UNAVAILABLE} (P38); or a
     * connection lost under the transaction:
     * <ul>
     *   <li>an {@link SQLException} with an SQLSTATE of class {@code 08} (connection exception), as a commit
     *       on a dropped connection fails; a retry stores the record, or finds it stored;</li>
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
            if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
                return true;
            }
            if (cause instanceof TransactionSystemException rollback && rollback.getApplicationException() != null
                    && isTransient(rollback.getApplicationException())) {
                return true;
            }
            if (cause instanceof AppException app
                    && (app.getErrorCode() == ErrorCode.DATABASE_ERROR
                        || app.getErrorCode() == ErrorCode.DOWNSTREAM_UNAVAILABLE)) {
                return true;
            }
        }
        return false;
    }
}
