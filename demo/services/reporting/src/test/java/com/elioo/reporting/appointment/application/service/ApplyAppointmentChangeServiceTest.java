package com.elioo.reporting.appointment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.reporting.appointment.application.port.in.dto.request.ApplyAppointmentChangeRequestDto;
import com.elioo.reporting.appointment.application.port.out.AppointmentViewPort;
import com.elioo.reporting.appointment.domain.AppointmentView;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.validation.ErrorCode;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("ApplyAppointmentChangeService")
class ApplyAppointmentChangeServiceTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final Instant STARTS_AT = Instant.parse("2026-12-03T09:30:00Z");

    @Mock
    private AppointmentViewPort appointmentViewPort;

    @InjectMocks
    private ApplyAppointmentChangeService service;

    private static ApplyAppointmentChangeRequestDto live(long version, String status) {
        return new ApplyAppointmentChangeRequestDto(ID, version, false, DOCTOR_ID, PATIENT_ID, STARTS_AT, status);
    }

    @Test
    @DisplayName("DELETED marks the copy deleted at the event's version and upserts nothing")
    void deletedMarks() {
        when(appointmentViewPort.markDeleted(ID, 4L)).thenReturn(Mono.just(true));

        StepVerifier.create(service.apply(new ApplyAppointmentChangeRequestDto(ID, 4, true, null, null, null, null)))
                .verifyComplete();

        verify(appointmentViewPort).markDeleted(ID, 4L);
        verify(appointmentViewPort, never()).upsert(any());
    }

    @Test
    @DisplayName("any other change upserts the copy built from the event")
    void otherwiseUpserts() {
        when(appointmentViewPort.upsert(any(AppointmentView.class))).thenReturn(Mono.just(true));

        StepVerifier.create(service.apply(live(2, "CONFIRMED")))
                .verifyComplete();

        ArgumentCaptor<AppointmentView> captor = ArgumentCaptor.forClass(AppointmentView.class);
        verify(appointmentViewPort).upsert(captor.capture());
        AppointmentView written = captor.getValue();
        assertThat(written.getId()).isEqualTo(ID);
        assertThat(written.getVersion()).isEqualTo(2L);
        assertThat(written.getDoctorId()).isEqualTo(DOCTOR_ID);
        assertThat(written.getPatientId()).isEqualTo(PATIENT_ID);
        assertThat(written.getStartsAt()).isEqualTo(STARTS_AT);
        assertThat(written.getStatus()).isEqualTo("CONFIRMED");
        verify(appointmentViewPort, never()).markDeleted(any(), anyLong());
    }

    @Test
    @DisplayName("an older or repeated event the copy ignores is not an error")
    void ignoredIsNotAnError() {
        when(appointmentViewPort.upsert(any(AppointmentView.class))).thenReturn(Mono.just(false));

        StepVerifier.create(service.apply(live(2, "REQUESTED")))
                .verifyComplete();
    }

    @Test
    @DisplayName("a version below 1 is FIELD_INVALID and never reaches the port, deleted or not")
    void invalidVersionRefused() {
        StepVerifier.create(service.apply(live(0, "REQUESTED")))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();
        StepVerifier.create(service.apply(new ApplyAppointmentChangeRequestDto(ID, 0, true, null, null, null, null)))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();

        verifyNoInteractions(appointmentViewPort);
    }

    @Test
    @DisplayName("a live change without a data field is FIELD_INVALID and never reaches the port")
    void missingDataRefused() {
        StepVerifier.create(service.apply(live(1, null)))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();

        verifyNoInteractions(appointmentViewPort);
    }

    @Test
    @DisplayName("the tombstone removes only through the port's deleted-only removal")
    void tombstoneRemoves() {
        when(appointmentViewPort.removeTombstoned(ID)).thenReturn(Mono.just(true));

        StepVerifier.create(service.removeTombstoned(ID))
                .verifyComplete();

        verify(appointmentViewPort).removeTombstoned(ID);
    }
}
