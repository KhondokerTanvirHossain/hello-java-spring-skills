package com.elioo.appointment.patient.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.patient.adapter.out.persistence.mapper.PatientEntityMapper;
import com.elioo.appointment.patient.adapter.out.persistence.repository.PatientJdbcRepository;

/**
 * The read's failure mapping (GUIDE §9, R3-R-2): an {@link AppException} from below keeps its code, any other failure
 * becomes {@code DATABASE_ERROR}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PatientPersistenceAdapter")
class PatientPersistenceAdapterTest {

    @Mock
    private PatientJdbcRepository repository;
    @Mock
    private PatientEntityMapper mapper;

    private PatientPersistenceAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new PatientPersistenceAdapter(repository, mapper);
    }

    @Test
    @DisplayName("findLiveByUserId() passes an AppException through with its code")
    void readBySubjectKeepsTheCode() {
        AppException below = new AppException(ErrorCode.FIELD_INVALID);
        when(repository.findLiveByUserId("user-p")).thenThrow(below);

        assertThat(catchThrowable(() -> adapter.findLiveByUserId("user-p"))).isSameAs(below);
    }

    @Test
    @DisplayName("findLiveByUserId() maps any other failure to DATABASE_ERROR, the cause attached")
    void readBySubjectMapsOtherFailures() {
        DataAccessResourceFailureException down = new DataAccessResourceFailureException("connection refused");
        when(repository.findLiveByUserId("user-p")).thenThrow(down);

        Throwable thrown = catchThrowable(() -> adapter.findLiveByUserId("user-p"));

        assertThat(((AppException) thrown).getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR);
        assertThat(thrown.getCause()).isSameAs(down);
    }
}
