package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/** A dependency outage is retried in place; anything else is a poison record (spec §5.4). */
@DisplayName("TransientFailures")
class TransientFailuresTest {

    @Test
    @DisplayName("an outage is transient: a timeout, a lost connection (however deeply wrapped), DATABASE_ERROR")
    void outagesAreTransient() {
        assertThat(TransientFailures.isTransient(new QueryTimeoutException("timeout"))).isTrue();
        assertThat(TransientFailures.isTransient(new RuntimeException(
                new IllegalStateException(new DataAccessResourceFailureException("connection refused"))))).isTrue();
        assertThat(TransientFailures.isTransient(new CannotCreateTransactionException("no connection"))).isTrue();
        assertThat(TransientFailures.isTransient(new AppException(ErrorCode.DATABASE_ERROR))).isTrue();
        assertThat(TransientFailures.isTransient(new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE))).isTrue();
    }

    @Test
    @DisplayName("a tenant the service cannot serve yet (TENANT_NOT_READY, P51) is transient: the partition waits for the directory")
    void tenantNotReadyIsTransient() {
        assertThat(TransientFailures.isTransient(new AppException(ErrorCode.TENANT_NOT_READY))).isTrue();
        assertThat(TransientFailures.isTransient(new ListenerExecutionFailedException("Listener failed",
                new IllegalStateException(new AppException(ErrorCode.TENANT_NOT_READY))))).isTrue();
        assertThat(TransientFailures.isTransient(new AppException(ErrorCode.TENANT_SUSPENDED))).isFalse();
        assertThat(TransientFailures.isTransient(new MissingTenantException())).isFalse();
    }

    @Test
    @DisplayName("anything else is not: a bad event, a conflict, a constraint, a bug, null")
    void everythingElseIsPoison() {
        assertThat(TransientFailures.isTransient(new InvalidEventException("version"))).isFalse();
        assertThat(TransientFailures.isTransient(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(TransientFailures.isTransient(new DataIntegrityViolationException("duplicate key"))).isFalse();
        assertThat(TransientFailures.isTransient(new IllegalArgumentException("bug"))).isFalse();
        assertThat(TransientFailures.isTransient(null)).isFalse();
    }

    @Test
    @DisplayName("a rollback that fails on the cut connection after an outage is transient: the outage decides, not the rollback")
    void failedRollbackAfterOutageIsTransient() {
        TransactionSystemException rollback = new TransactionSystemException("JDBC rollback failed",
                new SQLException("Connection is closed"));
        rollback.initApplicationException(new DataAccessResourceFailureException("terminating connection"));

        assertThat(TransientFailures.isTransient(new ListenerExecutionFailedException("listener", rollback))).isTrue();
    }

    @Test
    @DisplayName("a failed rollback after a poison failure stays poison")
    void failedRollbackAfterPoisonIsPoison() {
        TransactionSystemException rollback = new TransactionSystemException("JDBC rollback failed",
                new SQLException("rollback refused"));
        rollback.initApplicationException(new InvalidEventException("version"));

        assertThat(TransientFailures.isTransient(rollback)).isFalse();
    }

    @Test
    @DisplayName("a connection lost at commit (SQLSTATE class 08) or a server shutting down (57P01-57P03) is transient;"
            + " another SQLSTATE is not")
    void connectionLostAtCommitIsTransient() {
        assertThat(TransientFailures.isTransient(new TransactionSystemException("JDBC commit failed",
                new SQLException("An I/O error occurred while sending to the backend.", "08006")))).isTrue();
        assertThat(TransientFailures.isTransient(new SQLException("terminating connection", "57P01"))).isTrue();
        assertThat(TransientFailures.isTransient(new SQLException("the database system is shutting down", "57P03")))
                .isTrue();
        assertThat(TransientFailures.isTransient(new SQLException("query canceled", "57014"))).isFalse();
        assertThat(TransientFailures.isTransient(new SQLException("syntax", "42601"))).isFalse();
    }
}
