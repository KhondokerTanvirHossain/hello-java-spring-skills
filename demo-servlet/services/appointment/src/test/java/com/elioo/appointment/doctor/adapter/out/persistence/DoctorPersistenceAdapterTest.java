package com.elioo.appointment.doctor.adapter.out.persistence;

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
import com.elioo.appointment.doctor.adapter.out.persistence.mapper.DoctorEntityMapper;
import com.elioo.appointment.doctor.adapter.out.persistence.repository.DoctorJdbcRepository;

/**
 * The read's failure mapping (GUIDE §9, R3-R-2): an {@link AppException} from below keeps its code, any other failure
 * becomes {@code DATABASE_ERROR}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DoctorPersistenceAdapter")
class DoctorPersistenceAdapterTest {

    @Mock
    private DoctorJdbcRepository repository;
    @Mock
    private DoctorEntityMapper mapper;

    private DoctorPersistenceAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new DoctorPersistenceAdapter(repository, mapper);
    }

    @Test
    @DisplayName("findLiveByUserId() passes an AppException through with its code")
    void readBySubjectKeepsTheCode() {
        AppException below = new AppException(ErrorCode.FIELD_INVALID);
        when(repository.findLiveByUserId("user-d")).thenThrow(below);

        assertThat(catchThrowable(() -> adapter.findLiveByUserId("user-d"))).isSameAs(below);
    }

    @Test
    @DisplayName("findLiveByUserId() maps any other failure to DATABASE_ERROR, the cause attached")
    void readBySubjectMapsOtherFailures() {
        DataAccessResourceFailureException down = new DataAccessResourceFailureException("connection refused");
        when(repository.findLiveByUserId("user-d")).thenThrow(down);

        Throwable thrown = catchThrowable(() -> adapter.findLiveByUserId("user-d"));

        assertThat(((AppException) thrown).getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR);
        assertThat(thrown.getCause()).isSameAs(down);
    }
}
