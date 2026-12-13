package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import java.sql.SQLException;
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
     * translation turns more than a lost connection into {@code DataAccessResourceFailureException} (SQLSTATE classes 08,
     * 53, 54, 57 but 57014, and 58), so the driver's own exception decides, as on the reactive stack: a failed acquire
     * from the pool ({@code CannotCreateTransactionException}, a transient or non-transient connection exception), or an
     * {@code SQLException} whose SQLSTATE says the server or connection is gone (no state, class 08 connection exception,
     * 53 insufficient resources, 57P operator intervention such as a shutdown). A statement the server ended on a limit
     * ({@code 57014}, a query timeout; class 54, a program limit), a server-side system error (class 58) or a statement a
     * trigger refused is a database error.
     */
    static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CannotCreateTransactionException || t instanceof SQLTransientConnectionException
                    || t instanceof SQLNonTransientConnectionException) {
                return true;
            }
            if (t instanceof SQLException driver) {
                return serverOrConnectionGone(driver.getSQLState());
            }
            if (t instanceof DataAccessResourceFailureException && !hasDriverCause(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static boolean hasDriverCause(Throwable e) {
        for (Throwable t = e.getCause(); t != null && t.getCause() != t; t = t.getCause()) {
            if (t instanceof SQLException) {
                return true;
            }
        }
        return false;
    }

    private static boolean serverOrConnectionGone(String sqlState) {
        return sqlState == null || sqlState.startsWith("08") || sqlState.startsWith("53") || sqlState.startsWith("57P");
    }
}
