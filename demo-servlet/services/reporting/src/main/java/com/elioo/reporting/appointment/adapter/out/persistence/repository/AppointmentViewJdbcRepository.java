package com.elioo.reporting.appointment.adapter.out.persistence.repository;

import java.util.UUID;

import org.springframework.data.repository.Repository;

import com.elioo.reporting.appointment.adapter.out.persistence.entity.AppointmentViewEntity;

/**
 * The Appointment copy's Spring Data JDBC repository (GUIDE §9, §16, accepted: P50).
 *
 * <p>Extends the Spring Data marker {@link Repository}, not {@code GenericRepository}: a copy is not
 * a {@code BaseEntity} and is never saved. Its writes are the version-conditional statements of
 * {@link AppointmentViewJdbcRepositoryCustom}, and so is its one read, the daily counts, which names
 * {@code deleted = false}. No logging in repository interfaces.
 */
public interface AppointmentViewJdbcRepository extends Repository<AppointmentViewEntity, UUID>,
        AppointmentViewJdbcRepositoryCustom {
}
