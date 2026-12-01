package com.elioo.appointment.patient.adapter.in.controller;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.patient.application.port.in.PatientUseCase;
import com.elioo.appointment.patient.application.port.in.dto.request.PatientProfileRequestDto;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientResponseDto;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The caller's own patient profile.
 *
 * <ul>
 *   <li>POST   /api/v1/appointment/patient/me - register</li>
 *   <li>GET    /api/v1/appointment/patient/me - read</li>
 *   <li>PUT    /api/v1/appointment/patient/me - replace name and date of birth</li>
 *   <li>DELETE /api/v1/appointment/patient/me - soft-delete</li>
 * </ul>
 *
 * <p>The {@link Caller} is the verified token's subject (GUIDE §6, decided: D4); there is no id in
 * the path, so no one reaches another person's profile. HTTP binding only; plain return types, the
 * request runs on its own virtual thread.
 */
@RestController
@RequestMapping("/api/v1/appointment/patient/me")
@Tag(name = "Patient profile", description = "The caller's own patient profile")
@RequiredArgsConstructor
@Slf4j
public class PatientController {

    private final PatientUseCase useCase;

    @Operation(summary = "Register as a patient",
        description = "Creates the caller's profile. 409 CONFLICT when the caller already has one; "
            + "400 PATIENT_DATE_OF_BIRTH_IN_FUTURE or FIELD_INVALID.")
    @PostMapping
    public ResponseEntity<ApiResponse<PatientResponseDto>> register(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody PatientProfileRequestDto request) {
        log.debug("POST /patient/me");
        try {
            ResponseEntity<ApiResponse<PatientResponseDto>> response = ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(useCase.register(caller, request), "Patient registered successfully"));
            log.debug("POST /patient/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("POST /patient/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Read the caller's patient profile", description = "404 PATIENT_NOT_FOUND when none.")
    @GetMapping
    public ResponseEntity<ApiResponse<PatientResponseDto>> getOwn(@Parameter(hidden = true) Caller caller) {
        log.debug("GET /patient/me");
        try {
            ResponseEntity<ApiResponse<PatientResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.getOwn(caller), "Patient profile retrieved successfully"));
            log.debug("GET /patient/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /patient/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Replace the caller's name and date of birth",
        description = "404 PATIENT_NOT_FOUND when the caller has no profile.")
    @PutMapping
    public ResponseEntity<ApiResponse<PatientResponseDto>> updateOwn(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody PatientProfileRequestDto request) {
        log.debug("PUT /patient/me");
        try {
            ResponseEntity<ApiResponse<PatientResponseDto>> response = ResponseEntity.ok(
                ApiResponse.ok(useCase.updateOwn(caller, request), "Patient profile updated successfully"));
            log.debug("PUT /patient/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("PUT /patient/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Delete the caller's patient profile",
        description = "Soft delete; existing appointments stay. 404 PATIENT_NOT_FOUND when none.")
    @DeleteMapping
    public ResponseEntity<ApiResponse<Void>> deleteOwn(@Parameter(hidden = true) Caller caller) {
        log.debug("DELETE /patient/me");
        try {
            useCase.deleteOwn(caller);
            ResponseEntity<ApiResponse<Void>> response =
                ResponseEntity.ok(ApiResponse.<Void>ok(null, "Patient profile deleted successfully"));
            log.debug("DELETE /patient/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("DELETE /patient/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
