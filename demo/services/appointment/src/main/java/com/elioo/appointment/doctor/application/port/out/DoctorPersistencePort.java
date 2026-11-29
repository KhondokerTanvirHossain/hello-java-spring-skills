package com.elioo.appointment.doctor.application.port.out;

import java.time.Instant;
import java.util.UUID;

import com.elioo.appointment.doctor.domain.Doctor;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Storage for doctor profiles (GUIDE §9), in domain types. A doctor's own profile is found by token
 * subject; the directory reads live doctors, which are not anyone's private record.
 */
public interface DoctorPersistencePort {

    Mono<Doctor> create(Doctor doctor);

    Mono<Doctor> findLiveByUserId(String userId);

    Mono<Doctor> findLiveById(UUID id);

    /** One page of live doctors ordered by name; {@code specialty} may be null. */
    Flux<Doctor> findLivePage(String specialty, int page, int size);

    Mono<Long> countLive(String specialty);

    Mono<Doctor> updateProfile(Doctor doctor);

    Mono<Void> softDelete(UUID id, Instant deletedAt);
}
