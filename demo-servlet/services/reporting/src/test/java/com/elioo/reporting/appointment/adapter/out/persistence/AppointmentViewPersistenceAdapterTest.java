package com.elioo.reporting.appointment.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import com.elioo.reporting.appointment.adapter.out.persistence.mapper.AppointmentViewEntityMapper;
import com.elioo.reporting.appointment.adapter.out.persistence.repository.AppointmentViewJdbcRepository;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.validation.ErrorCode;

/**
 * The report read's failure mapping (GUIDE §9, R3-R-2): an {@link AppException} from below keeps its code, any other
 * failure becomes {@code DATABASE_ERROR}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AppointmentViewPersistenceAdapter")
class AppointmentViewPersistenceAdapterTest {

    private static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-03T00:00:00Z");

    @Mock
    private AppointmentViewJdbcRepository repository;
    @Mock
    private AppointmentViewEntityMapper mapper;

    private AppointmentViewPersistenceAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new AppointmentViewPersistenceAdapter(repository, mapper);
    }

    @Test
    @DisplayName("dailyCounts() passes an AppException through with its code")
    void countsKeepTheCode() {
        AppException below = new AppException(ErrorCode.FIELD_INVALID);
        when(repository.dailyCounts(FROM, TO)).thenThrow(below);

        assertThat(catchThrowable(() -> adapter.dailyCounts(FROM, TO))).isSameAs(below);
    }

    @Test
    @DisplayName("dailyCounts() maps any other failure to DATABASE_ERROR, the cause attached")
    void countsMapOtherFailures() {
        DataAccessResourceFailureException down = new DataAccessResourceFailureException("connection refused");
        when(repository.dailyCounts(FROM, TO)).thenThrow(down);

        Throwable thrown = catchThrowable(() -> adapter.dailyCounts(FROM, TO));

        assertThat(((AppException) thrown).getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR);
        assertThat(thrown.getCause()).isSameAs(down);
    }
}
