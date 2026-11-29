package com.elioo.appointment.patient.adapter.out.persistence.mapper;

import org.mapstruct.Mapper;

import com.elioo.appointment.patient.adapter.out.persistence.entity.PatientEntity;
import com.elioo.appointment.patient.domain.Patient;

/** Domain ↔ entity for Patient (GUIDE §9, decided: D9); entity → domain through {@code restore(…)}. */
@Mapper
public interface PatientEntityMapper {

    PatientEntity toEntity(Patient patient);

    default Patient toDomain(PatientEntity entity) {
        return Patient.restore(
                entity.getId(),
                entity.getUserId(),
                entity.getFullName(),
                entity.getDateOfBirth(),
                entity.getCreatedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedBy(),
                entity.getUpdatedAt(),
                entity.getDeletedAt());
    }
}
