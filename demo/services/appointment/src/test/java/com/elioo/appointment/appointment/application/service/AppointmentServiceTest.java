package com.elioo.appointment.appointment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.appointment.appointment.application.mapper.AppointmentAuditViewMapper;
import com.elioo.appointment.appointment.application.mapper.AppointmentResponseMapper;
import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.out.AppointmentAuditPort;
import com.elioo.appointment.appointment.application.port.out.AppointmentChangePort;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.application.port.out.dto.AppointmentAuditView;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.audit.AuditAction;
import com.elioo.appointment.core.idempotency.Claim;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.idempotency.IdempotencyPort;
import com.elioo.appointment.core.messaging.ChangeType;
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
    /** The port is mocked, so the key needs no fingerprint: the service only hands it on. */
    private static final IdempotencyKey KEY = IdempotencyKey.of(PATIENT.userId(), "key-1", "POST",
            "/api/v1/appointment/patient/appointments", Map.of(), null);

    @Mock
    private PatientUseCase patientUseCase;
    @Mock
    private DoctorUseCase doctorUseCase;
    @Mock
    private AppointmentPersistencePort port;
    @Mock
    private AppointmentChangePort changePort;
    @Mock
    private AppointmentAuditPort auditPort;
    @Mock
    private IdempotencyPort idempotencyPort;

    private AppointmentService service;

    @BeforeEach
    void setUp() {
        service = new AppointmentService(patientUseCase, doctorUseCase, port, changePort, auditPort,
                Mappers.getMapper(AppointmentAuditViewMapper.class),
                Mappers.getMapper(AppointmentResponseMapper.class), Clock.fixed(NOW, ZoneOffset.UTC), idempotencyPort);
        // A mocked reactive port answers nothing by itself: the audit calls complete, as the real adapter does.
        lenient().when(auditPort.changed(any(), any(), any())).thenReturn(Mono.empty());
        lenient().when(auditPort.viewed(any(), anyString())).thenReturn(Mono.empty());
    }

    private static Appointment stored(AppointmentStatus status) {
        return stored(status, 1L);
    }

    /** The row as the persistence port wrote it: the status change's write moved its version. */
    private static Appointment stored(AppointmentStatus status, long version) {
        return Appointment.restore(APPOINTMENT_ID, version, PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(86_400), "checkup", status,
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

    private void keyIsFree() {
        when(idempotencyPort.claim(KEY)).thenReturn(Mono.just(new Claim.Claimed()));
    }

    /** The change port writes the event; the service hands on what the persistence write returned. */
    private void changePortWrites() {
        when(changePort.changed(any(Appointment.class), any(ChangeType.class))).thenReturn(Mono.empty());
    }

    private void keyReplays() {
        when(idempotencyPort.claim(KEY)).thenReturn(Mono.just(new Claim.Replay("appointment", APPOINTMENT_ID, 201)));
    }

    @Nested
    @DisplayName("request()")
    class Request {

        @Test
        @DisplayName("stores a REQUESTED appointment for the caller's patient and the chosen doctor")
        void storesRequested() {
            keyIsFree();
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));
            when(port.create(any(Appointment.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
            changePortWrites();
            when(idempotencyPort.complete(eq(KEY), eq("appointment"), any(UUID.class), eq(201))).thenReturn(Mono.empty());

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), "checkup"), KEY))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.REQUESTED))
                    .verifyComplete();

            ArgumentCaptor<Appointment> captor = ArgumentCaptor.forClass(Appointment.class);
            verify(port).create(captor.capture());
            assertThat(captor.getValue().getPatientId()).isEqualTo(PATIENT_ID);
            assertThat(captor.getValue().getDoctorId()).isEqualTo(DOCTOR_ID);
            assertThat(captor.getValue().getVersion()).isEqualTo(1L);
        }

        @Test
        @DisplayName("refuses a start at the Clock's now and never touches the port")
        void refusesStartAtNow() {
            keyIsFree();
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));

            StepVerifier.create(service.request(PATIENT, new RequestAppointmentRequestDto(DOCTOR_ID, NOW, null), KEY))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_START_NOT_IN_FUTURE))
                    .verify();

            verify(port, never()).create(any());
            verify(changePort, never()).changed(any(), any());
            verify(idempotencyPort, never()).complete(any(), anyString(), any(), anyInt());
        }

        @Test
        @DisplayName("is DOCTOR_NOT_FOUND for an unknown doctor and never touches the port")
        void unknownDoctor() {
            keyIsFree();
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), null), KEY))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND))
                    .verify();

            verify(port, never()).create(any());
        }

        @Test
        @DisplayName("is PATIENT_NOT_FOUND when the caller has no patient profile")
        void noPatientProfile() {
            keyIsFree();
            when(patientUseCase.findByIdentity("user-p")).thenReturn(Mono.empty());
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), null), KEY))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.PATIENT_NOT_FOUND))
                    .verify();

            verify(port, never()).create(any());
        }

        // Idempotency-Key (GUIDE §9, accepted: P44): the claim is the first call inside the
        // transaction, complete(…) the last; a replay re-reads through the patient-scoped read.

        @Test
        @DisplayName("claims the key first, publishes CREATED after the write, and completes the key last")
        void claimsBeforeAnyWriteAndCompletesLast() {
            Appointment created = stored(AppointmentStatus.REQUESTED);
            keyIsFree();
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));
            when(port.create(any(Appointment.class))).thenReturn(Mono.just(created));
            changePortWrites();
            when(idempotencyPort.complete(KEY, "appointment", APPOINTMENT_ID, 201)).thenReturn(Mono.empty());

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), "checkup"), KEY))
                    .expectNextCount(1)
                    .verifyComplete();

            InOrder order = inOrder(idempotencyPort, patientUseCase, doctorUseCase, port, changePort);
            order.verify(idempotencyPort).claim(KEY);
            order.verify(patientUseCase).findByIdentity("user-p");
            order.verify(doctorUseCase).findLive(DOCTOR_ID);
            order.verify(port).create(any(Appointment.class));
            order.verify(changePort).changed(same(created), eq(ChangeType.CREATED));
            order.verify(idempotencyPort).complete(KEY, "appointment", APPOINTMENT_ID, 201);
            order.verifyNoMoreInteractions();
        }

        @Test
        @DisplayName("a replay reads the stored id through the patient-scoped read and writes nothing")
        void replayReadsTheStoredIdAndWritesNothing() {
            keyReplays();
            patientResolves();
            when(port.findLiveByIdAndPatient(APPOINTMENT_ID, PATIENT_ID))
                    .thenReturn(Mono.just(stored(AppointmentStatus.REQUESTED)));

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), "checkup"), KEY))
                    .assertNext(response -> assertThat(response.id()).isEqualTo(APPOINTMENT_ID))
                    .verifyComplete();

            verify(port, never()).create(any());
            verify(changePort, never()).changed(any(), any());
            verify(idempotencyPort, never()).complete(any(), anyString(), any(), anyInt());
        }

        @Test
        @DisplayName("a replay of an appointment gone since is APPOINTMENT_NOT_FOUND, like any read of it")
        void replayOfAGoneAppointmentIs404() {
            keyReplays();
            patientResolves();
            when(port.findLiveByIdAndPatient(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), "checkup"), KEY))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_NOT_FOUND))
                    .verify();

            verify(port, never()).create(any());
        }
    }

    @Nested
    @DisplayName("accept()")
    class Accept {

        @Test
        @DisplayName("stores CONFIRMED only if the row is still REQUESTED, then publishes the stored row as CONFIRMED")
        void confirmsGuarded() {
            Appointment persisted = stored(AppointmentStatus.CONFIRMED, 2L);
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.REQUESTED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED))).thenReturn(Mono.just(persisted));
            changePortWrites();

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.CONFIRMED))
                    .verifyComplete();

            InOrder order = inOrder(port, changePort);
            order.verify(port).changeStatus(any(), eq(AppointmentStatus.REQUESTED));
            order.verify(changePort).changed(same(persisted), eq(AppointmentChangePort.CONFIRMED));
            order.verifyNoMoreInteractions();
        }

        @Test
        @DisplayName("refuses a confirmed appointment and never writes")
        void refusesConfirmed() {
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.CONFIRMED)));

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();

            verify(port, never()).changeStatus(any(), any());
            verify(changePort, never()).changed(any(), any());
        }

        @Test
        @DisplayName("publishes nothing when another change won the race to the row")
        void lostRacePublishesNothing() {
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.REQUESTED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED)))
                    .thenReturn(Mono.error(new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT)));

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();

            verify(changePort, never()).changed(any(), any());
        }

        @Test
        @DisplayName("is APPOINTMENT_NOT_FOUND for an appointment addressed to another doctor, and never writes")
        void anotherDoctorsAppointment() {
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.empty());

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
        @DisplayName("stores DECLINED only if the row is still REQUESTED, then publishes the stored row as DECLINED")
        void declinesGuarded() {
            Appointment persisted = stored(AppointmentStatus.DECLINED, 2L);
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.REQUESTED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED))).thenReturn(Mono.just(persisted));
            changePortWrites();

            StepVerifier.create(service.decline(DOCTOR, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.DECLINED))
                    .verifyComplete();

            InOrder order = inOrder(port, changePort);
            order.verify(port).changeStatus(any(), eq(AppointmentStatus.REQUESTED));
            order.verify(changePort).changed(same(persisted), eq(AppointmentChangePort.DECLINED));
            order.verifyNoMoreInteractions();
        }

        @Test
        @DisplayName("refuses a declined appointment and publishes nothing")
        void refusesDeclined() {
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(stored(AppointmentStatus.DECLINED)));

            StepVerifier.create(service.decline(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();

            verify(port, never()).changeStatus(any(), any());
            verify(changePort, never()).changed(any(), any());
        }
    }

    @Nested
    @DisplayName("cancelOwn()")
    class CancelOwn {

        @Test
        @DisplayName("cancels a confirmed appointment of the caller's, guarded on CONFIRMED, then publishes it as CANCELLED")
        void cancelsConfirmed() {
            Appointment persisted = stored(AppointmentStatus.CANCELLED, 3L);
            patientResolves();
            when(port.findLiveByIdAndPatientForUpdate(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.just(stored(AppointmentStatus.CONFIRMED, 2L)));
            when(port.changeStatus(any(), eq(AppointmentStatus.CONFIRMED))).thenReturn(Mono.just(persisted));
            changePortWrites();

            StepVerifier.create(service.cancelOwn(PATIENT, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.status()).isEqualTo(AppointmentStatus.CANCELLED))
                    .verifyComplete();

            InOrder order = inOrder(port, changePort);
            order.verify(port).changeStatus(any(), eq(AppointmentStatus.CONFIRMED));
            order.verify(changePort).changed(same(persisted), eq(AppointmentChangePort.CANCELLED));
            order.verifyNoMoreInteractions();
        }

        @Test
        @DisplayName("refuses a cancelled appointment and publishes nothing")
        void refusesCancelled() {
            patientResolves();
            when(port.findLiveByIdAndPatientForUpdate(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.just(stored(AppointmentStatus.CANCELLED)));

            StepVerifier.create(service.cancelOwn(PATIENT, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();

            verify(port, never()).changeStatus(any(), any());
            verify(changePort, never()).changed(any(), any());
        }

        @Test
        @DisplayName("is APPOINTMENT_NOT_FOUND for another patient's appointment")
        void anotherPatientsAppointment() {
            patientResolves();
            when(port.findLiveByIdAndPatientForUpdate(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.empty());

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

    @Nested
    @DisplayName("audit trail (GUIDE §17, accepted: P46)")
    class Audit {

        @Test
        @DisplayName("requestAuditsCreated: the stored appointment is audited as CREATED, after the change event and before the key completes")
        void requestAuditsCreated() {
            Appointment created = stored(AppointmentStatus.REQUESTED);
            keyIsFree();
            patientResolves();
            when(doctorUseCase.findLive(DOCTOR_ID)).thenReturn(Mono.just(new DoctorRefDto(DOCTOR_ID)));
            when(port.create(any(Appointment.class))).thenReturn(Mono.just(created));
            changePortWrites();
            when(idempotencyPort.complete(KEY, "appointment", APPOINTMENT_ID, 201)).thenReturn(Mono.empty());

            StepVerifier.create(service.request(PATIENT,
                            new RequestAppointmentRequestDto(DOCTOR_ID, NOW.plusSeconds(60), "checkup"), KEY))
                    .expectNextCount(1)
                    .verifyComplete();

            InOrder order = inOrder(port, changePort, auditPort, idempotencyPort);
            order.verify(port).create(any(Appointment.class));
            order.verify(changePort).changed(same(created), eq(ChangeType.CREATED));
            order.verify(auditPort).changed(eq(null), eq(viewOf(created)), eq(AuditAction.CREATED));
            order.verify(idempotencyPort).complete(KEY, "appointment", APPOINTMENT_ID, 201);
        }

        @Test
        @DisplayName("acceptAuditsBeforeAndAfter: reads with the locking read, stores, then audits the row as read and as stored")
        void acceptAuditsBeforeAndAfter() {
            Appointment read = stored(AppointmentStatus.REQUESTED);
            Appointment persisted = stored(AppointmentStatus.CONFIRMED, 2L);
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(read));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED))).thenReturn(Mono.just(persisted));
            changePortWrites();

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID)).expectNextCount(1).verifyComplete();

            InOrder order = inOrder(port, changePort, auditPort);
            order.verify(port).findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID);
            order.verify(port).changeStatus(any(), eq(AppointmentStatus.REQUESTED));
            order.verify(changePort).changed(same(persisted), eq(AppointmentChangePort.CONFIRMED));
            order.verify(auditPort).changed(eq(viewOf(read)), eq(viewOf(persisted)), eq(AuditAction.of("ACCEPTED")));
            verify(port, never()).findLiveByIdAndDoctor(any(), any());
        }

        @Test
        @DisplayName("a patient's cancel and a doctor's decline are audited under their own words")
        void cancelAndDeclineUseTheirOwnWords() {
            Appointment read = stored(AppointmentStatus.REQUESTED);
            doctorResolves();
            patientResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(read));
            when(port.findLiveByIdAndPatientForUpdate(APPOINTMENT_ID, PATIENT_ID)).thenReturn(Mono.just(read));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED)))
                    .thenReturn(Mono.just(stored(AppointmentStatus.DECLINED, 2L)), Mono.just(stored(AppointmentStatus.CANCELLED, 2L)));
            changePortWrites();

            StepVerifier.create(service.decline(DOCTOR, APPOINTMENT_ID)).expectNextCount(1).verifyComplete();
            StepVerifier.create(service.cancelOwn(PATIENT, APPOINTMENT_ID)).expectNextCount(1).verifyComplete();

            verify(auditPort).changed(any(), any(), eq(AuditAction.of("DECLINED")));
            verify(auditPort).changed(any(), any(), eq(AuditAction.of("CANCELLED")));
        }

        @Test
        @DisplayName("refusedAcceptAuditsNothing: a refused step and a lost race write no audit event")
        void refusedAcceptAuditsNothing() {
            doctorResolves();
            when(port.findLiveByIdAndDoctorForUpdate(APPOINTMENT_ID, DOCTOR_ID))
                    .thenReturn(Mono.just(stored(AppointmentStatus.CONFIRMED)), Mono.just(stored(AppointmentStatus.REQUESTED)));
            when(port.changeStatus(any(), eq(AppointmentStatus.REQUESTED)))
                    .thenReturn(Mono.error(new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT)));

            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();
            StepVerifier.create(service.accept(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT))
                    .verify();

            verifyNoInteractions(auditPort);
        }

        @Test
        @DisplayName("doctorReadAuditsView: the doctor's read of one appointment is audited as VIEW_RECORD once it was found")
        void doctorReadAuditsView() {
            Appointment found = stored(AppointmentStatus.REQUESTED);
            doctorResolves();
            when(port.findLiveByIdAndDoctor(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.just(found));

            StepVerifier.create(service.getForDoctor(DOCTOR, APPOINTMENT_ID))
                    .assertNext(response -> assertThat(response.id()).isEqualTo(APPOINTMENT_ID))
                    .verifyComplete();

            verify(auditPort).viewed(viewOf(found), "VIEW_RECORD");
        }

        @Test
        @DisplayName("a doctor's read of an appointment addressed to another doctor is audited as nothing")
        void failedDoctorReadAuditsNothing() {
            doctorResolves();
            when(port.findLiveByIdAndDoctor(APPOINTMENT_ID, DOCTOR_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.getForDoctor(DOCTOR, APPOINTMENT_ID))
                    .expectErrorSatisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.APPOINTMENT_NOT_FOUND))
                    .verify();

            verifyNoInteractions(auditPort);
        }

        private AppointmentAuditView viewOf(Appointment appointment) {
            return new AppointmentAuditView(appointment.getId(), appointment.getPatientId(), appointment.getDoctorId(),
                    appointment.getStartsAt(), appointment.getReason(), appointment.getStatus());
        }
    }
}
