package com.elioo.care.appointment.adapter.out.persistence;

import org.springframework.stereotype.Component;

import com.elioo.care.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.care.appointment.adapter.out.persistence.repository.AppointmentR2dbcRepository;
import com.elioo.care.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.care.appointment.domain.Appointment;
import com.elioo.care.core.util.exception.AppException;
import com.elioo.care.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentPersistenceAdapter implements AppointmentPersistencePort {

    private final AppointmentR2dbcRepository repository;

    @Override
    public Mono<Appointment> create(Appointment appointment) {
        return repository.save(toEntity(appointment))
                .map(this::toDomain)
                .doOnSuccess(saved -> log.debug("Appointment persisted: id={}", saved.getId()))
                .doOnError(e -> log.error("Appointment insert failed: patientId={}", appointment.getPatientId(), e))
                .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save appointment", e));
    }

    @Override
    public Mono<Appointment> getById(String id) {
        return repository.findById(id)
                .map(this::toDomain);
    }

    private AppointmentEntity toEntity(Appointment appointment) {
        AppointmentEntity entity = new AppointmentEntity();
        entity.setId(appointment.getId());
        entity.setPatientId(appointment.getPatientId());
        entity.setDoctorId(appointment.getDoctorId());
        entity.setStartsAt(appointment.getStartsAt());
        return entity;
    }

    private Appointment toDomain(AppointmentEntity entity) {
        return Appointment.builder()
                .id(entity.getId())
                .patientId(entity.getPatientId())
                .doctorId(entity.getDoctorId())
                .startsAt(entity.getStartsAt())
                .build();
    }
}
