package com.elioo.appointment.doctor.adapter.out.persistence.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.doctor.adapter.out.persistence.entity.DoctorEntity;
import com.elioo.appointment.doctor.domain.Doctor;

/** Domain ↔ entity for Doctor (GUIDE §9, decided: D9); entity → domain through {@code restore(…)}. */
@Mapper
public interface DoctorEntityMapper {

    DoctorEntity toEntity(Doctor doctor);

    default Doctor toDomain(DoctorEntity entity) {
        return Doctor.restore(
                entity.getId(),
                entity.getUserId(),
                entity.getFullName(),
                entity.getSpecialty(),
                entity.getCreatedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedBy(),
                entity.getUpdatedAt(),
                entity.getDeletedAt());
    }
}
