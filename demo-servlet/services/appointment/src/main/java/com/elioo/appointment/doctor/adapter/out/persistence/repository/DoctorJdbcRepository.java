package com.elioo.appointment.doctor.adapter.out.persistence.repository;

import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import com.elioo.appointment.core.base.GenericRepository;
import com.elioo.appointment.doctor.adapter.out.persistence.entity.DoctorEntity;

/**
 * Doctor Spring Data JDBC repository: {@link GenericRepository} plus the one read by token
 * subject. No logging in repository interfaces.
 */
public interface DoctorJdbcRepository extends GenericRepository<DoctorEntity> {

    @Query("""
            SELECT * FROM appointment.doctor
            WHERE user_id = :userId
              AND deleted_at IS NULL
            """)
    Optional<DoctorEntity> findLiveByUserId(@Param("userId") String userId);
}
