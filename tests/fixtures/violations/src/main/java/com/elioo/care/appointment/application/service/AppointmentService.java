package com.elioo.care.appointment.application.service;

import org.springframework.stereotype.Service;

import com.elioo.care.appointment.application.port.in.AppointmentUseCase;
import com.elioo.care.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.care.appointment.domain.Appointment;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Service
@RequiredArgsConstructor
@Slf4j
public class AppointmentService implements AppointmentUseCase {

    private final AppointmentPersistencePort persistencePort;

    @Override
    public Mono<Appointment> book(Appointment appointment) {
        log.info("Booking appointment: {}", appointment);

        return persistencePort.create(appointment)
                .doOnSuccess(saved -> log.info("Appointment booked: id={}", saved.getId()))
                .doOnError(e -> log.error("Booking failed: {}", e.getMessage()));
    }

    @Override
    public Mono<Appointment> get(String id) {
        return persistencePort.getById(id);
    }
}
