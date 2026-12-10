package com.elioo.appointment.core.validation;

import lombok.Getter;

/**
 * The single error-code catalogue for this service (GUIDE §8).
 *
 * <p>Each constant carries its own HTTP status and default message. UPPER_SNAKE_CASE,
 * domain-prefixed for domain errors ({@code PATIENT_NOT_FOUND}). Never personal data or PHI in
 * a message. When this service adopts a shared core-commons, this becomes an enum implementing
 * the shared {@code ErrorCode} interface (GUIDE §3, P12).
 */
@Getter
public enum ErrorCode {

    // Request shape
    FIELD_REQUIRED(400, "Field is required"),
    FIELD_INVALID(400, "Field has invalid value"),
    REQUEST_INVALID(400, "Request could not be read"),

    // Access
    AUTH_REQUIRED(401, "Authentication required"),
    AUTH_FORBIDDEN(403, "Access denied"),
    // A service that serves tenants (P51): the caller's tenant is suspended or leaving, or uses another access mode
    TENANT_SUSPENDED(403, "Tenant is suspended"),
    TENANT_MODE_MISMATCH(403, "This tenant does not use this access mode"),

    // Generic lookups; prefer a domain-prefixed code such as PATIENT_NOT_FOUND
    NOT_FOUND(404, "Resource not found"),
    // A write the database refused by a constraint (unique, foreign key, check)
    CONFLICT(409, "Conflicts with existing data"),
    // The same Idempotency-Key still running, or sent with another request (P44)
    IDEMPOTENCY_IN_PROGRESS(409, "A request with this Idempotency-Key is still running; retry later"),
    IDEMPOTENCY_KEY_REUSED(422, "This Idempotency-Key was used for a different request"),

    // Domain codes go here, one block per slice
    // patient
    PATIENT_NOT_FOUND(404, "Patient not found"),
    PATIENT_DATE_OF_BIRTH_IN_FUTURE(400, "Date of birth cannot be in the future"),

    // doctor
    DOCTOR_NOT_FOUND(404, "Doctor not found"),

    // appointment
    APPOINTMENT_NOT_FOUND(404, "Appointment not found"),
    APPOINTMENT_START_NOT_IN_FUTURE(400, "An appointment must start in the future"),
    APPOINTMENT_STATUS_CONFLICT(409, "The appointment's status does not allow this change"),

    // Infrastructure
    // A released route switched off by its feature flag (P41); an unreleased one answers HTTP_404
    FEATURE_DISABLED(503, "Temporarily unavailable"),
    DOWNSTREAM_UNAVAILABLE(503, "A dependent service is unavailable"),
    // The tenant is not read, provisioned or placed here yet (P51); the answer carries Retry-After
    TENANT_NOT_READY(503, "Tenant is not ready yet; retry shortly", 5),
    DATABASE_ERROR(500, "Database operation failed"),
    INTERNAL_ERROR(500, "Unexpected error");

    private final int httpStatus;
    private final String message;
    /** Seconds a client should wait before it retries, sent as {@code Retry-After}; 0 means the code carries none. */
    private final int retryAfterSeconds;

    ErrorCode(int httpStatus, String message) {
        this(httpStatus, message, 0);
    }

    ErrorCode(int httpStatus, String message, int retryAfterSeconds) {
        this.httpStatus = httpStatus;
        this.message = message;
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
