package com.elioo.appointment.doctor.adapter.in.controller;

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
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The caller's own doctor profile.
 *
 * <ul>
 *   <li>POST   /api/v1/appointment/doctor/me - register</li>
 *   <li>GET    /api/v1/appointment/doctor/me - read</li>
 *   <li>PUT    /api/v1/appointment/doctor/me - replace name and specialty</li>
 *   <li>DELETE /api/v1/appointment/doctor/me - soft-delete</li>
 * </ul>
 *
 * <p>The {@link Caller} is the verified token's subject (GUIDE §6, decided: D4); there is no id in
 * the path. HTTP binding only; plain return types, the request runs on its own virtual thread.
 */
@RestController
@RequestMapping("/api/v1/appointment/doctor/me")
@Tag(name = "Doctor profile", description = "The caller's own doctor profile")
@RequiredArgsConstructor
@Slf4j
public class DoctorController {

    private final DoctorUseCase useCase;

    @Operation(summary = "Register as a doctor",
        description = "Creates the caller's doctor profile. 409 CONFLICT when the caller already has one.")
    @PostMapping
    public ResponseEntity<ApiResponse<DoctorResponseDto>> register(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody DoctorProfileRequestDto request) {
        log.debug("POST /doctor/me");
        try {
            ResponseEntity<ApiResponse<DoctorResponseDto>> response = ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(useCase.register(caller, request), "Doctor registered successfully"));
            log.debug("POST /doctor/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("POST /doctor/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Read the caller's doctor profile", description = "404 DOCTOR_NOT_FOUND when none.")
    @GetMapping
    public ResponseEntity<ApiResponse<DoctorResponseDto>> getOwn(@Parameter(hidden = true) Caller caller) {
        log.debug("GET /doctor/me");
        try {
            ResponseEntity<ApiResponse<DoctorResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.getOwn(caller), "Doctor profile retrieved successfully"));
            log.debug("GET /doctor/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /doctor/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Replace the caller's name and specialty",
        description = "404 DOCTOR_NOT_FOUND when the caller has no profile.")
    @PutMapping
    public ResponseEntity<ApiResponse<DoctorResponseDto>> updateOwn(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody DoctorProfileRequestDto request) {
        log.debug("PUT /doctor/me");
        try {
            ResponseEntity<ApiResponse<DoctorResponseDto>> response = ResponseEntity.ok(
                ApiResponse.ok(useCase.updateOwn(caller, request), "Doctor profile updated successfully"));
            log.debug("PUT /doctor/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("PUT /doctor/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(summary = "Delete the caller's doctor profile",
        description = "Soft delete; the doctor leaves the directory, appointments stay. 404 DOCTOR_NOT_FOUND when none.")
    @DeleteMapping
    public ResponseEntity<ApiResponse<Void>> deleteOwn(@Parameter(hidden = true) Caller caller) {
        log.debug("DELETE /doctor/me");
        try {
            useCase.deleteOwn(caller);
            ResponseEntity<ApiResponse<Void>> response =
                ResponseEntity.ok(ApiResponse.<Void>ok(null, "Doctor profile deleted successfully"));
            log.debug("DELETE /doctor/me done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("DELETE /doctor/me failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
