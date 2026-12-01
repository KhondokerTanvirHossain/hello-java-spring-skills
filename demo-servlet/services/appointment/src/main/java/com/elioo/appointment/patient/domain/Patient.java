package com.elioo.appointment.patient.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

import com.elioo.appointment.core.base.BaseDomain;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.Getter;

/**
 * A patient's profile, one per verified caller (GUIDE §5). Always valid (decided: D5, D6): a name
 * of 1 to {@value #NAME_MAX_LENGTH} characters and a date of birth that is not in the future.
 * {@code toString()} prints the id only: the name and date of birth are personal data.
 */
@Getter
public final class Patient implements BaseDomain {

    /** The longest name; the table's CHECK holds the same number. */
    public static final int NAME_MAX_LENGTH = 120;

    private final UUID id;
    private final String userId;
    private final String fullName;
    private final LocalDate dateOfBirth;
    private final String createdBy;
    private final Instant createdAt;
    private final String updatedBy;
    private final Instant updatedAt;
    private final Instant deletedAt;

    private Patient(UUID id, String userId, String fullName, LocalDate dateOfBirth, String createdBy,
                    Instant createdAt, String updatedBy, Instant updatedAt, Instant deletedAt) {
        this.id = id;
        this.userId = userId;
        this.fullName = fullName;
        this.dateOfBirth = dateOfBirth;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
        this.updatedBy = updatedBy;
        this.updatedAt = updatedAt;
        this.deletedAt = deletedAt;
    }

    /** A new profile for the caller {@code userId} (the token's subject); {@code today} is the Clock's date. */
    public static Patient register(String userId, String fullName, LocalDate dateOfBirth, LocalDate today) {
        Objects.requireNonNull(userId, "userId");
        return new Patient(Ids.newId(), userId, validName(fullName), validDateOfBirth(dateOfBirth, today),
                null, null, null, null, null);
    }

    /** The same profile with a new name and date of birth, under the same rules. */
    public Patient withProfile(String newFullName, LocalDate newDateOfBirth, LocalDate today) {
        return new Patient(id, userId, validName(newFullName), validDateOfBirth(newDateOfBirth, today),
                createdBy, createdAt, updatedBy, updatedAt, deletedAt);
    }

    /** A stored row, rebuilt by the persistence adapter. */
    public static Patient restore(UUID id, String userId, String fullName, LocalDate dateOfBirth, String createdBy,
                                  Instant createdAt, String updatedBy, Instant updatedAt, Instant deletedAt) {
        return new Patient(id, userId, fullName, dateOfBirth, createdBy, createdAt, updatedBy, updatedAt, deletedAt);
    }

    private static String validName(String name) {
        String given = name == null ? "" : name.strip();
        if (given.isEmpty() || given.length() > NAME_MAX_LENGTH) {
            throw new AppException(ErrorCode.FIELD_INVALID, "fullName");
        }
        return given;
    }

    private static LocalDate validDateOfBirth(LocalDate dateOfBirth, LocalDate today) {
        Objects.requireNonNull(today, "today");
        if (dateOfBirth == null) {
            throw new AppException(ErrorCode.FIELD_INVALID, "dateOfBirth");
        }
        if (dateOfBirth.isAfter(today)) {
            throw new AppException(ErrorCode.PATIENT_DATE_OF_BIRTH_IN_FUTURE);
        }
        return dateOfBirth;
    }

    @Override
    public String toString() {
        return "Patient[id=" + id + "]";
    }
}
