package com.elioo.appointment.doctor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.application.mapper.DoctorResponseMapper;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.out.DoctorPersistencePort;
import com.elioo.appointment.doctor.domain.Doctor;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("DoctorService")
class DoctorServiceTest {

    private static final Caller CALLER = new Caller("user-d", Set.of("DOCTOR"));

    @Mock
    private DoctorPersistencePort port;

    private DoctorService service;

    @BeforeEach
    void setUp() {
        service = new DoctorService(port, Mappers.getMapper(DoctorResponseMapper.class),
                Clock.fixed(Instant.parse("2026-11-30T08:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("register() stores the caller's profile")
    void registers() {
        when(port.create(any(Doctor.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.register(CALLER, new DoctorProfileRequestDto("Dr. Nusrat", "Cardiology")))
                .assertNext(response -> assertThat(response.specialty()).isEqualTo("Cardiology"))
                .verifyComplete();
    }

    @Test
    @DisplayName("register() refuses a blank specialty and never touches the port")
    void refusesBlankSpecialty() {
        StepVerifier.create(service.register(CALLER, new DoctorProfileRequestDto("Dr. Nusrat", " ")))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();

        verify(port, never()).create(any());
    }

    @Test
    @DisplayName("listDirectory() treats a blank specialty as no filter and returns the total")
    void listsDirectory() {
        Doctor doctor = Doctor.register("user-d", "Dr. Nusrat", "Cardiology");
        when(port.findLivePage(null, 0, 20)).thenReturn(Flux.just(doctor));
        when(port.countLive(null)).thenReturn(Mono.just(41L));

        StepVerifier.create(service.listDirectory("  ", 0, 20))
                .assertNext(page -> {
                    assertThat(page.items()).extracting(item -> item.id()).containsExactly(doctor.getId());
                    assertThat(page.totalElements()).isEqualTo(41L);
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("getFromDirectory() is DOCTOR_NOT_FOUND for an unknown id")
    void unknownDoctor() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-000000000002");
        when(port.findLiveById(id)).thenReturn(Mono.empty());

        StepVerifier.create(service.getFromDirectory(id))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND))
                .verify();
    }

    @Test
    @DisplayName("deleteOwn() is DOCTOR_NOT_FOUND when the caller has no profile")
    void deleteWithoutProfile() {
        when(port.findLiveByUserId("user-d")).thenReturn(Mono.empty());

        StepVerifier.create(service.deleteOwn(CALLER))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND))
                .verify();
        verify(port, never()).softDelete(any(), any());
    }
}
