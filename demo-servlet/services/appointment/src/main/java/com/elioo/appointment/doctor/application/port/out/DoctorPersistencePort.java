package com.elioo.appointment.doctor.application.port.out;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import com.elioo.appointment.doctor.domain.Doctor;

/**
 * Storage for doctor profiles (GUIDE §9), in domain types. A doctor's own profile is found by token
 * subject; the directory reads live doctors, which are not anyone's private record.
 */
public interface DoctorPersistencePort {

    Doctor create(Doctor doctor);

    Optional<Doctor> findLiveByUserId(String userId);

    Optional<Doctor> findLiveById(UUID id);

    /** One page of live doctors ordered by name, with the total; {@code specialty} may be null. */
    Page<Doctor> findLivePage(String specialty, Pageable pageable);

    Doctor updateProfile(Doctor doctor);

    void softDelete(UUID id, Instant deletedAt);
}
