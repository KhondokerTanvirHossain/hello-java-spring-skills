package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * What a database failure means to the analytics persistence adapters (P52, R14): whether the database is away
 * (a dependency, {@code DOWNSTREAM_UNAVAILABLE}) or the statement failed (a database error). One place, so the
 * report's adapter and the tenant removal's classify alike.
 */
final class DatabaseFailures {

    private DatabaseFailures() {
    }

    /**
     * No connection or no transaction start, or a connection lost: anywhere along the cause chain. Spring's JDBC
     * translation already keeps the two apart: a lost or refused connection (SQLSTATE class 08) is a
     * {@code DataAccessResourceFailureException}, a failed acquire from the pool a {@code CannotCreateTransactionException}
     * or a transient connection exception, while a statement a trigger refused or the server cancelled on a limit is
     * an uncategorized or timeout exception, a database error.
     */
    static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof DataAccessResourceFailureException || t instanceof CannotCreateTransactionException
                    || t instanceof SQLTransientConnectionException || t instanceof SQLNonTransientConnectionException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
