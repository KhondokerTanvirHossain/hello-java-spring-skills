package com.elioo.appointment.patient.adapter.out.persistence.repository;

import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import com.elioo.appointment.core.base.GenericRepository;
import com.elioo.appointment.patient.adapter.out.persistence.entity.PatientEntity;

/**
 * Patient Spring Data JDBC repository: {@link GenericRepository} plus the one read by token
 * subject. No logging in repository interfaces.
 */
public interface PatientJdbcRepository extends GenericRepository<PatientEntity> {

    @Query("""
            SELECT * FROM appointment.patient
            WHERE user_id = :userId
              AND deleted_at IS NULL
            """)
    Optional<PatientEntity> findLiveByUserId(@Param("userId") String userId);
}
