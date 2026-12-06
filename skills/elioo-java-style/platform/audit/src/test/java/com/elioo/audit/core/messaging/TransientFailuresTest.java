package com.elioo.audit.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

import com.elioo.audit.core.util.exception.AppException;
import com.elioo.audit.core.validation.ErrorCode;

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
    @DisplayName("anything else is not: a bad record, a conflict, a constraint, a bug, null")
    void everythingElseIsPoison() {
        assertThat(TransientFailures.isTransient(new IllegalStateException("version"))).isFalse();
        assertThat(TransientFailures.isTransient(new AppException(ErrorCode.CONFLICT))).isFalse();
        assertThat(TransientFailures.isTransient(new DataIntegrityViolationException("duplicate key"))).isFalse();
        assertThat(TransientFailures.isTransient(new IllegalArgumentException("bug"))).isFalse();
        assertThat(TransientFailures.isTransient(null)).isFalse();
    }
}
