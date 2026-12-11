package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientResourceException;

/**
 * What a database failure means to the analytics persistence adapters (P52, R14): whether the database is away
 * (a dependency, {@code DOWNSTREAM_UNAVAILABLE}) or the statement failed (a database error). One place, so the
 * report's adapter and the tenant removal's classify alike.
 */
final class DatabaseFailures {

    private DatabaseFailures() {
    }

    /**
     * No connection or no transaction start, or a connection lost: anywhere along the cause chain. Spring turns most
     * driver errors into {@code DataAccessResourceFailureException}, so the driver's own exception decides: a timeout, or a
     * resource error whose SQLSTATE says the server or connection is gone (no state, class 08 connection exception, 53
     * insufficient resources, 57P operator intervention such as a shutdown). A statement the server ended on a limit
     * ({@code 57014}, a {@code statement_timeout}) or that a trigger refused is a database error.
     */
    static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CannotCreateTransactionException || t instanceof R2dbcTimeoutException) {
                return true;
            }
            if (t instanceof R2dbcException driver) {
                return (driver instanceof R2dbcNonTransientResourceException
                        || driver instanceof R2dbcTransientResourceException) && serverOrConnectionGone(driver.getSqlState());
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
            if (t instanceof R2dbcException) {
                return true;
            }
        }
        return false;
    }

    private static boolean serverOrConnectionGone(String sqlState) {
        return sqlState == null || sqlState.startsWith("08") || sqlState.startsWith("53") || sqlState.startsWith("57P");
    }
}
