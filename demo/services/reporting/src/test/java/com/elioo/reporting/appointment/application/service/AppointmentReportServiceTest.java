package com.elioo.reporting.appointment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.reporting.appointment.application.port.in.dto.response.DailyCountResponseDto;
import com.elioo.reporting.appointment.application.port.out.AppointmentViewPort;
import com.elioo.reporting.appointment.domain.DailyCount;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.validation.ErrorCode;

import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/** The report's range at its exact boundaries, both directions (GUIDE §11). */
@ExtendWith(MockitoExtension.class)
@DisplayName("AppointmentReportService")
class AppointmentReportServiceTest {

    private static final UUID DOCTOR_A = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    private static final UUID DOCTOR_B = UUID.fromString("00000000-0000-7000-8000-00000000000b");
    private static final LocalDate DEC_1 = LocalDate.parse("2026-12-01");

    @Mock
    private AppointmentViewPort appointmentViewPort;

    @InjectMocks
    private AppointmentReportService service;

    private void refusedAsFieldInvalid(LocalDate from, LocalDate to) {
        StepVerifier.create(service.dailyCounts(from, to))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();
    }

    @Test
    @DisplayName("from..to is read as [from 00:00 UTC, the day after to 00:00 UTC), in the port's order")
    void readsTheUtcDaysInclusive() {
        LocalDate dec2 = DEC_1.plusDays(1);
        when(appointmentViewPort.dailyCounts(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-03T00:00:00Z")))
                .thenReturn(Flux.just(new DailyCount(DOCTOR_A, DEC_1, 2), new DailyCount(DOCTOR_B, DEC_1, 1),
                        new DailyCount(DOCTOR_A, dec2, 3)));

        StepVerifier.create(service.dailyCounts(DEC_1, dec2))
                .assertNext(counts -> assertThat(counts).containsExactly(
                        new DailyCountResponseDto(DOCTOR_A, DEC_1, 2),
                        new DailyCountResponseDto(DOCTOR_B, DEC_1, 1),
                        new DailyCountResponseDto(DOCTOR_A, dec2, 3)))
                .verifyComplete();
    }

    @Test
    @DisplayName("one day (from = to) is a range; no copies is an empty list")
    void oneDayWithNothing() {
        when(appointmentViewPort.dailyCounts(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-02T00:00:00Z")))
                .thenReturn(Flux.empty());

        StepVerifier.create(service.dailyCounts(DEC_1, DEC_1))
                .assertNext(counts -> assertThat(counts).isEmpty())
                .verifyComplete();
    }

    @Test
    @DisplayName("31 days, the longest range, is accepted")
    void thirtyOneDaysAccepted() {
        LocalDate dec31 = LocalDate.parse("2026-12-31");
        when(appointmentViewPort.dailyCounts(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z")))
                .thenReturn(Flux.empty());

        StepVerifier.create(service.dailyCounts(DEC_1, dec31))
                .assertNext(counts -> assertThat(counts).isEmpty())
                .verifyComplete();

        verify(appointmentViewPort).dailyCounts(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"));
    }

    @Test
    @DisplayName("32 days is FIELD_INVALID and never reaches the port")
    void thirtyTwoDaysRefused() {
        refusedAsFieldInvalid(DEC_1, LocalDate.parse("2027-01-01"));

        verifyNoInteractions(appointmentViewPort);
    }

    @Test
    @DisplayName("to one day before from is FIELD_INVALID and never reaches the port")
    void toBeforeFromRefused() {
        refusedAsFieldInvalid(DEC_1, DEC_1.minusDays(1));

        verifyNoInteractions(appointmentViewPort);
    }

    @Test
    @DisplayName("a missing from or to is FIELD_INVALID and never reaches the port")
    void missingDayRefused() {
        refusedAsFieldInvalid(null, DEC_1);
        refusedAsFieldInvalid(DEC_1, null);

        verifyNoInteractions(appointmentViewPort);
    }
}
