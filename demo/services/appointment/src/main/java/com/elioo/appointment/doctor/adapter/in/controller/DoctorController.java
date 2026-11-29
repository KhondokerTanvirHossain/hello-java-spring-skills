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
import reactor.core.publisher.Mono;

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
 * <p>The {@link Caller} is the verified token's subject (GUIDE §6); no id in the path.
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
    public Mono<ResponseEntity<ApiResponse<DoctorResponseDto>>> register(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody DoctorProfileRequestDto request) {
        log.debug("POST /doctor/me");
        return useCase.register(caller, request)
            .map(created -> ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(created, "Doctor registered successfully")))
            .doOnSuccess(response -> log.debug("POST /doctor/me done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("POST /doctor/me failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "Read the caller's doctor profile", description = "404 DOCTOR_NOT_FOUND when none.")
    @GetMapping
    public Mono<ResponseEntity<ApiResponse<DoctorResponseDto>>> getOwn(@Parameter(hidden = true) Caller caller) {
        log.debug("GET /doctor/me");
        return useCase.getOwn(caller)
            .map(found -> ResponseEntity.ok(ApiResponse.ok(found, "Doctor profile retrieved successfully")))
            .doOnSuccess(response -> log.debug("GET /doctor/me done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("GET /doctor/me failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "Replace the caller's name and specialty",
        description = "404 DOCTOR_NOT_FOUND when the caller has no profile.")
    @PutMapping
    public Mono<ResponseEntity<ApiResponse<DoctorResponseDto>>> updateOwn(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody DoctorProfileRequestDto request) {
        log.debug("PUT /doctor/me");
        return useCase.updateOwn(caller, request)
            .map(updated -> ResponseEntity.ok(ApiResponse.ok(updated, "Doctor profile updated successfully")))
            .doOnSuccess(response -> log.debug("PUT /doctor/me done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("PUT /doctor/me failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "Delete the caller's doctor profile",
        description = "Soft delete; the doctor leaves the directory, appointments stay. 404 DOCTOR_NOT_FOUND when none.")
    @DeleteMapping
    public Mono<ResponseEntity<ApiResponse<Void>>> deleteOwn(@Parameter(hidden = true) Caller caller) {
        log.debug("DELETE /doctor/me");
        return useCase.deleteOwn(caller)
            .then(Mono.fromSupplier(() -> ResponseEntity.ok(ApiResponse.<Void>ok(null, "Doctor profile deleted successfully"))))
            .doOnSuccess(response -> log.debug("DELETE /doctor/me done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("DELETE /doctor/me failed: error={}", ErrorCodes.of(e)));
    }
}
