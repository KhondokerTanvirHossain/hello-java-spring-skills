package com.elioo.appointment.patient.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.patient.application.mapper.PatientResponseMapper;
import com.elioo.appointment.patient.application.port.in.dto.request.PatientProfileRequestDto;
import com.elioo.appointment.patient.application.port.out.PatientPersistencePort;
import com.elioo.appointment.patient.domain.Patient;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("PatientService")
class PatientServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-30T08:00:00Z");
    private static final LocalDate TODAY = LocalDate.parse("2026-11-30");
    private static final Caller CALLER = new Caller("user-p", Set.of("PATIENT"));

    @Mock
    private PatientPersistencePort port;

    private PatientService service;

    @BeforeEach
    void setUp() {
        service = new PatientService(port, Mappers.getMapper(PatientResponseMapper.class), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Patient stored() {
        return Patient.register("user-p", "Rahim", LocalDate.parse("1990-04-12"), TODAY);
    }

    @Nested
    @DisplayName("register()")
    class Register {

        @Test
        @DisplayName("stores the caller's profile under their subject")
        void storesProfile() {
            when(port.create(any(Patient.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));

            StepVerifier.create(service.register(CALLER, new PatientProfileRequestDto("Rahim", LocalDate.parse("1990-04-12"))))
                    .assertNext(response -> assertThat(response.fullName()).isEqualTo("Rahim"))
                    .verifyComplete();
        }

        @Test
        @DisplayName("refuses a date of birth after the Clock's today and never touches the port")
        void refusesFutureBirth() {
            StepVerifier.create(service.register(CALLER, new PatientProfileRequestDto("Rahim", TODAY.plusDays(1))))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.PATIENT_DATE_OF_BIRTH_IN_FUTURE))
                    .verify();

            verify(port, never()).create(any());
        }
    }

    @Nested
    @DisplayName("getOwn(), updateOwn(), deleteOwn()")
    class Own {

        @Test
        @DisplayName("getOwn is PATIENT_NOT_FOUND when the caller has no profile")
        void noProfile() {
            when(port.findLiveByUserId("user-p")).thenReturn(Mono.empty());

            StepVerifier.create(service.getOwn(CALLER))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.PATIENT_NOT_FOUND))
                    .verify();
        }

        @Test
        @DisplayName("updateOwn stores the new name for the caller's own profile")
        void updatesOwn() {
            when(port.findLiveByUserId("user-p")).thenReturn(Mono.just(stored()));
            when(port.updateProfile(any(Patient.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));

            StepVerifier.create(service.updateOwn(CALLER, new PatientProfileRequestDto("Rahim Uddin", LocalDate.parse("1990-04-12"))))
                    .assertNext(response -> assertThat(response.fullName()).isEqualTo("Rahim Uddin"))
                    .verifyComplete();
        }

        @Test
        @DisplayName("deleteOwn soft-deletes the caller's own profile at the Clock's now")
        void deletesOwn() {
            Patient patient = stored();
            when(port.findLiveByUserId("user-p")).thenReturn(Mono.just(patient));
            when(port.softDelete(patient.getId(), NOW)).thenReturn(Mono.empty());

            StepVerifier.create(service.deleteOwn(CALLER)).verifyComplete();

            verify(port).softDelete(patient.getId(), NOW);
        }
    }
}
