package com.elioo.analytics.appointmentsperdoctorday.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

/** The range rule, in both directions, at its exact boundaries (GUIDE §5, §11). */
@DisplayName("ReportRange")
class ReportRangeTest {

    private static final LocalDate FROM = LocalDate.of(2026, 1, 1);

    @Test
    @DisplayName("refuses a from after the to")
    void fromAfterToIsRefused() {
        assertThatThrownBy(() -> ReportRange.of(FROM.plusDays(1), FROM))
                .isInstanceOfSatisfying(AppException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }

    @Test
    @DisplayName("refuses a span of 367 days")
    void spanOf367DaysIsRefused() {
        assertThatThrownBy(() -> ReportRange.of(FROM, FROM.plusDays(366)))
                .isInstanceOfSatisfying(AppException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }

    @Test
    @DisplayName("allows a span of 366 days, the longest")
    void spanOf366DaysIsAllowed() {
        ReportRange range = ReportRange.of(FROM, FROM.plusDays(365));

        assertThat(range.from()).isEqualTo(FROM);
        assertThat(range.to()).isEqualTo(FROM.plusDays(365));
    }

    @Test
    @DisplayName("allows the same day")
    void sameDayIsAllowed() {
        ReportRange range = ReportRange.of(FROM, FROM);

        assertThat(range.from()).isEqualTo(range.to());
    }

    @Test
    @DisplayName("refuses a missing from or to")
    void missingBoundIsRefused() {
        assertThatThrownBy(() -> ReportRange.of(null, FROM)).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> ReportRange.of(FROM, null)).isInstanceOf(AppException.class);
    }
}
