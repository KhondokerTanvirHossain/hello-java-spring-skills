package com.elioo.appointment.appointment.adapter.out.persistence.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;

/** Domain ↔ entity for Appointment (GUIDE §9, decided: D9); entity → domain through {@code restore(…)}. */
@Mapper
public interface AppointmentEntityMapper {

    AppointmentEntity toEntity(Appointment appointment);

    default Appointment toDomain(AppointmentEntity entity) {
        return Appointment.restore(
                entity.getId(),
                entity.getVersion(),
                entity.getPatientId(),
                entity.getDoctorId(),
                entity.getStartsAt(),
                entity.getReason(),
                AppointmentStatus.valueOf(entity.getStatus()),
                entity.getCreatedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedBy(),
                entity.getUpdatedAt(),
                entity.getDeletedAt());
    }
}
