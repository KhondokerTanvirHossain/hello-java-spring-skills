package {{root}}.{{feature}}.adapter.out.persistence;

import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

import {{root}}.{{feature}}.adapter.out.persistence.repository.AppointmentsPerDoctorDayJdbcRepository;
import {{root}}.{{feature}}.application.port.out.AppointmentsPerDoctorDayPersistencePort;
import {{root}}.{{feature}}.domain.AppointmentsPerDoctorDay;
import {{root}}.{{feature}}.domain.ReportRange;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * JDBC persistence adapter for the appointments-per-doctor-day report (P52).
 *
 * <p>The repository opens the transactions: every read, and the refresh (read committed, with a timeout, so a hung
 * statement cannot hold the scheduler's thread for ever); with a scope, its first statement sets {@code app.tenant}.
 * The analytics database is a copy fed from elsewhere, so it behaves as a dependency (R14): a connection that cannot
 * be had, or that is lost, becomes {@code AppException(DOWNSTREAM_UNAVAILABLE)}, logged here once as a WARN with no
 * stack; every other failure becomes {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once,
 * with the stack trace. An {@code AppException} passes through as it is. Ids and counts at DEBUG, never rows.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentsPerDoctorDayPersistenceAdapter implements AppointmentsPerDoctorDayPersistencePort {

    private final AppointmentsPerDoctorDayJdbcRepository repository;

    @Override
    public List<AppointmentsPerDoctorDay> find(String tenantScope, ReportRange range, UUID doctorId) {
        try {
            List<AppointmentsPerDoctorDay> rows = repository.find(tenantScope, range.from(), range.to(), doctorId);
            log.debug("Report read: {}, scoped={}, rows={}", range, tenantScope != null, rows.size());
            return rows;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            throw failed("read", e);
        }
    }

    @Override
    public int refreshIncrementally(Instant now) {
        try {
            int changed = repository.refreshIncrementally(now);
            log.debug("Report refresh persisted: rows={}", changed);
            return changed;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            throw failed("refresh", e);
        }
    }

    /** What a database failure becomes: a dependency that is away, or a database error. */
    private AppException failed(String what, RuntimeException e) {
        if (unreachable(e)) {
            log.warn("Analytics database unavailable on {}: error={}", what, ErrorCodes.of(e));
            return new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "The analytics database is unavailable", e);
        }
        log.error("Report {} failed", what, e);
        return new AppException(ErrorCode.DATABASE_ERROR, "Failed to " + what + " the report", e);
    }

    /** No connection or no transaction start, or a connection lost: anywhere along the cause chain. */
    private static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof DataAccessResourceFailureException || t instanceof CannotCreateTransactionException
                    || t instanceof SQLTransientConnectionException || t instanceof SQLNonTransientConnectionException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
