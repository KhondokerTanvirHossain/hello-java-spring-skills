package com.elioo.appointment.doctor.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.Pageable;
import org.springframework.data.relational.core.query.Criteria;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.adapter.out.persistence.mapper.DoctorEntityMapper;
import com.elioo.appointment.doctor.adapter.out.persistence.repository.DoctorR2dbcRepository;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * The reads' failure mapping (GUIDE §9, R3-R-2): an {@link AppException} from below keeps its code, any other failure
 * becomes {@code DATABASE_ERROR}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DoctorPersistenceAdapter")
class DoctorPersistenceAdapterTest {

    private static final AppException BELOW = new AppException(ErrorCode.FIELD_INVALID);

    @Mock
    private DoctorR2dbcRepository repository;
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
        when(repository.findLiveByUserId("user-d")).thenReturn(Mono.error(BELOW));

        StepVerifier.create(adapter.findLiveByUserId("user-d"))
                .expectErrorSatisfies(e -> assertThat(e).isSameAs(BELOW))
                .verify();
    }

    @Test
    @DisplayName("findLiveById() passes an AppException through with its code")
    void readByIdKeepsTheCode() {
        UUID id = UUID.randomUUID();
        when(repository.findLiveById(id)).thenReturn(Mono.error(BELOW));

        StepVerifier.create(adapter.findLiveById(id))
                .expectErrorSatisfies(e -> assertThat(e).isSameAs(BELOW))
                .verify();
    }

    @Test
    @DisplayName("findLivePage() passes an AppException through with its code")
    void pageKeepsTheCode() {
        when(repository.selectByCriteria(any(Criteria.class), any(Pageable.class))).thenReturn(Flux.error(BELOW));

        StepVerifier.create(adapter.findLivePage(null, 0, 20))
                .expectErrorSatisfies(e -> assertThat(e).isSameAs(BELOW))
                .verify();
    }

    @Test
    @DisplayName("countLive() passes an AppException through with its code")
    void countKeepsTheCode() {
        when(repository.countByCriteria(any(Criteria.class))).thenReturn(Mono.error(BELOW));

        StepVerifier.create(adapter.countLive(null))
                .expectErrorSatisfies(e -> assertThat(e).isSameAs(BELOW))
                .verify();
    }

    @Test
    @DisplayName("findLiveByUserId() maps any other failure to DATABASE_ERROR, the cause attached")
    void readBySubjectMapsOtherFailures() {
        DataAccessResourceFailureException down = new DataAccessResourceFailureException("connection refused");
        when(repository.findLiveByUserId("user-d")).thenReturn(Mono.error(down));

        StepVerifier.create(adapter.findLiveByUserId("user-d"))
                .expectErrorSatisfies(e -> {
                    assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.DATABASE_ERROR);
                    assertThat(e.getCause()).isSameAs(down);
                })
                .verify();
    }
}
