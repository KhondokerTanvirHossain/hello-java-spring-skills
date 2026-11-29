package com.elioo.appointment.appointment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.appointment.appointment.application.mapper.AppointmentResponseMapper;
import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorRefDto;
import com.elioo.appointment.patient.application.port.in.PatientUseCase;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientRefDto;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("AppointmentService")
class AppointmentServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-30T08:00:00Z");
    private static final Caller PATIENT = new Caller("user-p", Set.of("PATIENT"));
    private static final Caller DOCTOR = new Caller("user-d", Set.of("DOCTOR"));
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final UUID APPOINTMENT_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");

    @Mock
    private PatientUseCase patientUseCase;
    @Mock
    private DoctorUseCase doctorUseCase;
    @Mock
    private AppointmentPersistencePort port;

    private AppointmentService service;

    @BeforeEach
    void setUp() {
        service = new AppointmentService(patientUseCase, doctorUseCase, port,
                Mappers.getMapper(AppointmentResponseMapper.class), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Appointment stored(AppointmentStatus status) {
        return Appointment.restore(APPOINTMENT_ID, PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(86_400), "checkup", status,
                "user-p", NOW, "user-p", NOW, null);
    }

    private void patientResolves() {
        when(patientUseCase.findByIdentity("user-p")).thenReturn(Mono.just(new PatientRefDto(PATIENT_ID)));
    }

    private void doctorResolves() {
        when(doctorUseCase.findByIdentity("user-d")).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));
    }

    private static ErrorCode codeOf(Throwable e) {
        return ((AppException) e).getErrorCode();
    }

    @Nested
    @DisplayName("request()")
    class Request {

        @Test
        @DisplayName("stores a REQUESTED appointment for the caller's patient and the chosen doctor")
        void storesRequested() {
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));
            when(port.create(any(Appointment.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), "checkup")))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.REQUESTED))
                    .verifyComplete();

            ArgumentCaptor<Appointment> captor = ArgumentCaptor.forClass(Appointment.class);
            verify(port).create(captor.capture());
            assertThat(captor.getValue().getPatientId()).isEqualTo(PATIENT_ID);
            assertThat(captor.getValue().getDoctorId()).isEqualTo(DOCTOR_ID);
        }

        @Test
        @DisplayName("refuses a start at the Clock's now and never touches the port")
        void refusesStartAtNow() {
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));

            StepVerifier.create(service.request(PATIENT, new RequestAppointmentRequestDto(DOCTOR_ID, NOW, null)))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_START_NOT_IN_FUTURE))
                    .verify();

            verify(port, never()).create(any());
        }

        @Test
        @DisplayName("is DOCTOR_NOT_FOUND for an unknown doctor and never touches the port")
        void unknownDoctor() {
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), null)))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND))
                    .verify();

            verify(port, never()).create(any());
        }

        @Test
        @DisplayName("is PATIENT_NOT_FOUND when the caller has no patient profile")
        void noPatientProfile() {
            when(patientUseCase.findByIdentity("user-p")).thenReturn(Mono.empty());
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), null)))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.PATIENT_NOT_FOUND))
                    .verify();

            verify(port, never()).create(any());
        }
    }

    @Nested
    @DisplayName("accept()")
    class Accept {

        @Test
        @DisplayName("stores CONFIRMED only if the row is still REQUESTED")
        void confirmsGuarded() {
            doctorResolves();
            when(port.findLiveByIdAndDoctor(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.REQUESTED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED))).thenAnswer(call -> Mono.just(call.getArgument(0)));

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.CONFIRMED))
                    .verifyComplete();
        }

        @Test
        @DisplayName("refuses a confirmed appointment and never writes")
        void refusesConfirmed() {
            doctorResolves();
            when(port.findLiveByIdAndDoctor(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.CONFIRMED)));

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();

            verify(port, never()).changeStatus(any(), any());
        }

        @Test
        @DisplayName("is APPOINTMENT_NOT_FOUND for an appointment addressed to another doctor, and never writes")
        void anotherDoctorsAppointment() {
            doctorResolves();
            when(port.findLiveByIdAndDoctor(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_NOT_FOUND))
                    .verify();

            verify(port, never()).changeStatus(any(), any());
        }

        @Test
        @DisplayName("is DOCTOR_NOT_FOUND when the caller has no doctor profile")
        void noDoctorProfile() {
            when(doctorUseCase.findByIdentity("user-d")).thenReturn(Mono.empty());

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND))
                    .verify();
        }
    }

    @Nested
    @DisplayName("decline()")
    class Decline {

        @Test
        @DisplayName("stores DECLINED only if the row is still REQUESTED")
        void declinesGuarded() {
            doctorResolves();
            when(port.findLiveByIdAndDoctor(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.REQUESTED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED))).thenAnswer(call -> Mono.just(call.getArgument(0)));

            StepVerifier.create(service.decline(DOCTOR, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.DECLINED))
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("cancelOwn()")
    class CancelOwn {

        @Test
        @DisplayName("cancels a confirmed appointment of the caller's, guarded on CONFIRMED")
        void cancelsConfirmed() {
            patientResolves();
            when(port.findLiveByIdAndPatient(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.just(stored(AppointmentStatus.CONFIRMED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.CONFIRMED))).thenAnswer(call -> Mono.just(call.getArgument(0)));

            StepVerifier.create(service.cancelOwn(PATIENT, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.CANCELLED))
                    .verifyComplete();
        }

        @Test
        @DisplayName("is APPOINTMENT_NOT_FOUND for another patient's appointment")
        void anotherPatientsAppointment() {
            patientResolves();
            when(port.findLiveByIdAndPatient(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.cancelOwn(PATIENT, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_NOT_FOUND))
                    .verify();

            verify(port, never()).changeStatus(any(), any());
        }
    }

    @Nested
    @DisplayName("listOwn() and listForDoctor()")
    class Lists {

        @Test
        @DisplayName("listOwn returns the page and the total for the caller's patient")
        void listOwnPage() {
            patientResolves();
            when(port.findLiveByPatient(PATIENT_ID, null, 0, 20)).thenReturn(Flux.just(stored(AppointmentStatus.REQUESTED)));
            when(port.countLiveByPatient(PATIENT_ID, null)).thenReturn(Mono.just(1L));

            StepVerifier.create(service.listOwn(PATIENT, null, 0, 20))
                    .assertNext(page -> {
                        assertThat(page.items()).hasSize(1);
                        assertThat(page.totalElements()).isEqualTo(1L);
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("listForDoctor reads only the calling doctor's appointments")
        void listForDoctorPage() {
            doctorResolves();
            when(port.findLiveByDoctor(DOCTOR_ID, AppointmentStatus.REQUESTED, 0, 20))
                    .thenReturn(Flux.just(stored(AppointmentStatus.REQUESTED)));
            when(port.countLiveByDoctor(DOCTOR_ID, AppointmentStatus.REQUESTED)).thenReturn(Mono.just(1L));

            StepVerifier.create(service.listForDoctor(DOCTOR, AppointmentStatus.REQUESTED, 0, 20))
                    .assertNext(page -> assertThat(page.items()).extracting(item -> item.doctorId()).containsExactly(DOCTOR_ID))
                    .verifyComplete();
        }
    }
}
