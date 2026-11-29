package com.elioo.appointment.patient.adapter.out.persistence.repository;

import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.query.Param;

import com.elioo.appointment.core.base.GenericRepository;
import com.elioo.appointment.patient.adapter.out.persistence.entity.PatientEntity;

import reactor.core.publisher.Mono;

/**
 * Patient R2DBC repository: {@link GenericRepository} plus the one read by token subject. No logging
 * in repository interfaces.
 */
public interface PatientR2dbcRepository extends GenericRepository<PatientEntity> {

    @Query("""
            SELECT * FROM appointment.patient
            WHERE user_id = :userId
              AND deleted_at IS NULL
            """)
    Mono<PatientEntity> findLiveByUserId(@Param("userId") String userId);
}
