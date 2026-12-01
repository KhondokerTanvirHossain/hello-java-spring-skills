package com.elioo.appointment.patient.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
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
import com.elioo.appointment.patient.application.port.in.dto.response.PatientResponseDto;
import com.elioo.appointment.patient.application.port.out.PatientPersistencePort;
import com.elioo.appointment.patient.domain.Patient;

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

    private static ErrorCode codeOf(Throwable e) {
        return ((AppException) e).getErrorCode();
    }

    @Nested
    @DisplayName("register()")
    class Register {

        @Test
        @DisplayName("stores the caller's profile under their subject")
        void storesProfile() {
            when(port.create(any(Patient.class))).thenAnswer(call -> call.getArgument(0));

            PatientResponseDto response = service.register(CALLER,
                    new PatientProfileRequestDto("Rahim", LocalDate.parse("1990-04-12")));

            assertThat(response.fullName()).isEqualTo("Rahim");
        }

        @Test
        @DisplayName("refuses a date of birth after the Clock's today and never touches the port")
        void refusesFutureBirth() {
            assertThatThrownBy(() -> service.register(CALLER, new PatientProfileRequestDto("Rahim", TODAY.plusDays(1))))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.PATIENT_DATE_OF_BIRTH_IN_FUTURE));

            verify(port, never()).create(any());
        }
    }

    @Nested
    @DisplayName("getOwn(), updateOwn(), deleteOwn()")
    class Own {

        @Test
        @DisplayName("getOwn is PATIENT_NOT_FOUND when the caller has no profile")
        void noProfile() {
            when(port.findLiveByUserId("user-p")).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.getOwn(CALLER))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.PATIENT_NOT_FOUND));
        }

        @Test
        @DisplayName("updateOwn stores the new name for the caller's own profile")
        void updatesOwn() {
            when(port.findLiveByUserId("user-p")).thenReturn(Optional.of(stored()));
            when(port.updateProfile(any(Patient.class))).thenAnswer(call -> call.getArgument(0));

            PatientResponseDto response = service.updateOwn(CALLER,
                    new PatientProfileRequestDto("Rahim Uddin", LocalDate.parse("1990-04-12")));

            assertThat(response.fullName()).isEqualTo("Rahim Uddin");
        }

        @Test
        @DisplayName("updateOwn refuses a date of birth after today and never writes")
        void updateRefusesFutureBirth() {
            when(port.findLiveByUserId("user-p")).thenReturn(Optional.of(stored()));

            assertThatThrownBy(() -> service.updateOwn(CALLER, new PatientProfileRequestDto("Rahim", TODAY.plusDays(1))))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.PATIENT_DATE_OF_BIRTH_IN_FUTURE));

            verify(port, never()).updateProfile(any());
        }

        @Test
        @DisplayName("deleteOwn soft-deletes the caller's own profile at the Clock's now")
        void deletesOwn() {
            Patient patient = stored();
            when(port.findLiveByUserId("user-p")).thenReturn(Optional.of(patient));

            service.deleteOwn(CALLER);

            verify(port).softDelete(patient.getId(), NOW);
        }
    }

    @Nested
    @DisplayName("findByIdentity()")
    class FindByIdentity {

        @Test
        @DisplayName("answers the live patient's id for a known subject")
        void knownSubject() {
            Patient patient = stored();
            when(port.findLiveByUserId("user-p")).thenReturn(Optional.of(patient));

            assertThat(service.findByIdentity("user-p").id()).isEqualTo(patient.getId());
        }

        @Test
        @DisplayName("refuses an unknown subject with PATIENT_NOT_FOUND")
        void unknownSubject() {
            when(port.findLiveByUserId("nobody")).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.findByIdentity("nobody"))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.PATIENT_NOT_FOUND));
        }
    }
}
