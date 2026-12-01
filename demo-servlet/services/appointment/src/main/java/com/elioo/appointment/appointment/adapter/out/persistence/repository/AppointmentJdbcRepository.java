package com.elioo.appointment.appointment.adapter.out.persistence.repository;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.core.base.OwnedRepository;

/**
 * Appointment Spring Data JDBC repository. {@link OwnedRepository} supplies the patient's side,
 * scoped to the owner (accepted: P21); {@link AppointmentRepositoryCustom} the doctor's side and the
 * guarded status change. No logging in repository interfaces.
 */
public interface AppointmentJdbcRepository extends OwnedRepository<AppointmentEntity>, AppointmentRepositoryCustom {
}
