package com.elioo.appointment.doctor.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.elioo.appointment.core.base.BaseDomain;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.Getter;

/**
 * A doctor's profile, one per verified caller (GUIDE §5). Always valid (decided: D5, D6): a name of
 * 1 to {@value #NAME_MAX_LENGTH} characters and a specialty of 1 to {@value #SPECIALTY_MAX_LENGTH}.
 * {@code toString()} prints the id only.
 */
@Getter
public final class Doctor implements BaseDomain {

    public static final int NAME_MAX_LENGTH = 120;
    public static final int SPECIALTY_MAX_LENGTH = 80;

    private final UUID id;
    private final String userId;
    private final String fullName;
    private final String specialty;
    private final String createdBy;
    private final Instant createdAt;
    private final String updatedBy;
    private final Instant updatedAt;
    private final Instant deletedAt;

    private Doctor(UUID id, String userId, String fullName, String specialty, String createdBy, Instant createdAt,
                   String updatedBy, Instant updatedAt, Instant deletedAt) {
        this.id = id;
        this.userId = userId;
        this.fullName = fullName;
        this.specialty = specialty;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
        this.updatedBy = updatedBy;
        this.updatedAt = updatedAt;
        this.deletedAt = deletedAt;
    }

    /** A new profile for the caller {@code userId} (the token's subject). */
    public static Doctor register(String userId, String fullName, String specialty) {
        Objects.requireNonNull(userId, "userId");
        return new Doctor(Ids.newId(), userId, valid(fullName, NAME_MAX_LENGTH, "fullName"),
                valid(specialty, SPECIALTY_MAX_LENGTH, "specialty"), null, null, null, null, null);
    }

    /** The same profile with a new name and specialty, under the same rules. */
    public Doctor withProfile(String newFullName, String newSpecialty) {
        return new Doctor(id, userId, valid(newFullName, NAME_MAX_LENGTH, "fullName"),
                valid(newSpecialty, SPECIALTY_MAX_LENGTH, "specialty"), createdBy, createdAt, updatedBy, updatedAt,
                deletedAt);
    }

    /** A stored row, rebuilt by the persistence adapter. */
    public static Doctor restore(UUID id, String userId, String fullName, String specialty, String createdBy,
                                 Instant createdAt, String updatedBy, Instant updatedAt, Instant deletedAt) {
        return new Doctor(id, userId, fullName, specialty, createdBy, createdAt, updatedBy, updatedAt, deletedAt);
    }

    private static String valid(String text, int maxLength, String field) {
        String given = text == null ? "" : text.strip();
        if (given.isEmpty() || given.length() > maxLength) {
            throw new AppException(ErrorCode.FIELD_INVALID, field);
        }
        return given;
    }

    @Override
    public String toString() {
        return "Doctor[id=" + id + "]";
    }
}
