package com.elioo.reporting.appointment.application.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.reporting.appointment.application.port.in.AppointmentReportUseCase;
import com.elioo.reporting.appointment.application.port.in.dto.response.DailyCountResponseDto;
import com.elioo.reporting.appointment.application.port.out.AppointmentViewPort;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.util.exception.ErrorCodes;
import com.elioo.reporting.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Implements {@link AppointmentReportUseCase} from the copy (GUIDE §16): one read, no transaction.
 * The days are UTC days: from..to inclusive is the start instants in [from 00:00Z, the day after to
 * 00:00Z). Who may ask is the route's role (admin, accepted: P20), not this service's.
 *
 * <p>Logs follow GUIDE §7: DEBUG entry and result size, WARN where a range is refused, DEBUG
 * pass-through with {@code ErrorCodes.of(e)}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AppointmentReportService implements AppointmentReportUseCase {

    /** The longest range one report reads, in days, from and to included. */
    static final long MAX_DAYS = 31;

    private final AppointmentViewPort appointmentViewPort;

    @Transactional(readOnly = true)
    @Override
    public List<DailyCountResponseDto> dailyCounts(LocalDate from, LocalDate to) {
        log.debug("Counting appointments per doctor per day: from={}, to={}", from, to);
        try {
            requireRange(from, to);
            List<DailyCountResponseDto> counts = appointmentViewPort.dailyCounts(startOf(from), startOf(to.plusDays(1)))
                    .stream()
                    .map(count -> new DailyCountResponseDto(count.doctorId(), count.day(), count.count()))
                    .toList();
            log.debug("Counted appointments per doctor per day: from={}, to={}, lines={}", from, to, counts.size());
            return counts;
        } catch (RuntimeException e) {
            log.debug("Counting appointments per doctor per day failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    /** to before from, a span over {@link #MAX_DAYS} days or a missing day is {@code FIELD_INVALID}. */
    private static void requireRange(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MAX_DAYS) {
            log.warn("Appointment count range refused: from={}, to={}", from, to);
            throw new AppException(ErrorCode.FIELD_INVALID, "from..to is 1 to " + MAX_DAYS + " days, to not before from");
        }
    }

    private static Instant startOf(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }
}
