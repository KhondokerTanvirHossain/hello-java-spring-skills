package com.elioo.appointment.core.messaging;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Which failures a consumer retries in place (spec §5.4): a database or other dependency that is
 * unavailable, backing off without limit while the partition pauses. Anything else is a poison
 * record: a few attempts, then the dead-letter topic.
 */
public final class TransientFailures {

    private TransientFailures() {
    }

    /**
     * True when the cause chain holds a {@link TransientDataAccessException}, a
     * {@link DataAccessResourceFailureException}, a {@link CannotCreateTransactionException}, or an
     * {@link AppException} with {@code DATABASE_ERROR} or {@code DOWNSTREAM_UNAVAILABLE} (P38).
     */
    public static boolean isTransient(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof TransientDataAccessException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof CannotCreateTransactionException) {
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
