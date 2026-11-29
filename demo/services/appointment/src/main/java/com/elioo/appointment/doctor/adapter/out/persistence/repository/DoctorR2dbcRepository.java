package com.elioo.appointment.doctor.adapter.out.persistence.repository;

import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.query.Param;

import com.elioo.appointment.core.base.GenericRepository;
import com.elioo.appointment.doctor.adapter.out.persistence.entity.DoctorEntity;

import reactor.core.publisher.Mono;

/** Doctor R2DBC repository: {@link GenericRepository} plus the read by token subject. */
public interface DoctorR2dbcRepository extends GenericRepository<DoctorEntity> {

    @Query("""
            SELECT * FROM appointment.doctor
            WHERE user_id = :userId
              AND deleted_at IS NULL
            """)
    Mono<DoctorEntity> findLiveByUserId(@Param("userId") String userId);
}
