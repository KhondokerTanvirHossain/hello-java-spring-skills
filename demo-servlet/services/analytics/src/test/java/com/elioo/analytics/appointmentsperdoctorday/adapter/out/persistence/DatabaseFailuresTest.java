package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Which database failures mean "the database is away" (P52, R14): the driver's SQLSTATE decides, as on the reactive
 * stack, not Spring's {@code DataAccessResourceFailureException}, which also covers a program limit (54) and a
 * server-side system error (58). Each failure goes through the translation {@code JdbcClient} applies.
 */
@DisplayName("DatabaseFailures")
class DatabaseFailuresTest {

    private static final SQLExceptionSubclassTranslator TRANSLATOR = new SQLExceptionSubclassTranslator();

    /** As {@code JdbcTemplate} translates a driver error: an uncategorized exception when no translator knows it. */
    private static DataAccessException failure(String sqlState) {
        SQLException driver = new SQLException("failed", sqlState);
        DataAccessException translated = TRANSLATOR.translate("report", "SELECT 1", driver);
        return translated != null ? translated : new UncategorizedSQLException("report", "SELECT 1", driver);
    }

    @ParameterizedTest(name = "SQLSTATE {0}: unreachable {1}")
    @DisplayName("the SQLSTATE decides: 08, 53 and 57P are the database away; 54, 58, 57000, 57014 and the rest a database error")
    @CsvSource({
            "08006, true", "08001, true", "53300, true", "57P01, true", "57P03, true",
            "54001, false", "58030, false", "57000, false", "57014, false", "P0001, false", "23505, false"
    })
    void sqlStateDecides(String sqlState, boolean unreachable) {
        assertThat(DatabaseFailures.unreachable(failure(sqlState))).isEqualTo(unreachable);
    }

    @Test
    @DisplayName("no connection from the pool, or no transaction start, is the database away")
    void noConnectionIsUnreachable() {
        SQLTransientConnectionException pool = new SQLTransientConnectionException("Connection is not available");

        assertThat(DatabaseFailures.unreachable(new CannotCreateTransactionException("no connection", pool))).isTrue();
        assertThat(DatabaseFailures.unreachable(failure(null))).as("a driver error with no state").isTrue();
        assertThat(DatabaseFailures.unreachable(new DataAccessResourceFailureException("gone"))).isTrue();
    }

    @Test
    @DisplayName("a failure with no database cause is not the database away")
    void otherFailureIsNotUnreachable() {
        assertThat(DatabaseFailures.unreachable(new IllegalStateException("bug"))).isFalse();
    }
}
