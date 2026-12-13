package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.r2dbc.connection.ConnectionFactoryUtils;
import org.springframework.transaction.CannotCreateTransactionException;

import io.r2dbc.spi.R2dbcBadGrammarException;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientResourceException;

/**
 * Which database failures mean "the database is away" (P52, R14): the driver's SQLSTATE decides, as on the servlet
 * stack. Each driver failure goes through the translation {@code DatabaseClient} applies.
 */
@DisplayName("DatabaseFailures")
class DatabaseFailuresTest {

    @ParameterizedTest(name = "SQLSTATE {0}: unreachable {1}")
    @DisplayName("the SQLSTATE decides: 08, 53 and 57P are the database away; 54, 58, 57000 and the rest a database error")
    @CsvSource({
            "08006, true", "08001, true", "53300, true", "57P01, true", "57P03, true",
            "54001, false", "58030, false", "57000, false"
    })
    void sqlStateDecides(String sqlState, boolean unreachable) {
        assertThat(DatabaseFailures.unreachable(ConnectionFactoryUtils.convertR2dbcException("report", "SELECT 1",
                new R2dbcNonTransientResourceException("failed", sqlState)))).isEqualTo(unreachable);
        assertThat(DatabaseFailures.unreachable(ConnectionFactoryUtils.convertR2dbcException("report", "SELECT 1",
                new R2dbcTransientResourceException("failed", sqlState)))).isEqualTo(unreachable);
    }

    @Test
    @DisplayName("a timeout, no transaction start or a resource error with no state is the database away")
    void noConnectionIsUnreachable() {
        assertThat(DatabaseFailures.unreachable(ConnectionFactoryUtils.convertR2dbcException("report", "SELECT 1",
                new R2dbcTimeoutException("timed out")))).isTrue();
        assertThat(DatabaseFailures.unreachable(new CannotCreateTransactionException("no connection"))).isTrue();
        assertThat(DatabaseFailures.unreachable(ConnectionFactoryUtils.convertR2dbcException("report", "SELECT 1",
                new R2dbcNonTransientResourceException("failed")))).as("a driver error with no state").isTrue();
        assertThat(DatabaseFailures.unreachable(new DataAccessResourceFailureException("gone"))).isTrue();
    }

    @Test
    @DisplayName("a statement the server refused, or a failure with no database cause, is not the database away")
    void otherFailureIsNotUnreachable() {
        assertThat(DatabaseFailures.unreachable(ConnectionFactoryUtils.convertR2dbcException("report", "SELECT 1",
                new R2dbcBadGrammarException("bad", "42601")))).isFalse();
        assertThat(DatabaseFailures.unreachable(new IllegalStateException("bug"))).isFalse();
    }
}
