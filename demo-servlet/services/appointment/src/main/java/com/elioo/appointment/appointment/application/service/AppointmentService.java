package com.elioo.appointment.appointment.application.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.appointment.application.mapper.AppointmentAuditViewMapper;
import com.elioo.appointment.appointment.application.mapper.AppointmentResponseMapper;
import com.elioo.appointment.appointment.application.port.in.AppointmentUseCase;
import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentResponseDto;
import com.elioo.appointment.appointment.application.port.out.AppointmentAuditPort;
import com.elioo.appointment.appointment.application.port.out.AppointmentChangePort;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.audit.AuditAction;
import com.elioo.appointment.core.idempotency.Claim;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.idempotency.IdempotencyPort;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorRefDto;
import com.elioo.appointment.patient.application.port.in.PatientUseCase;
import com.elioo.appointment.patient.application.port.in.dto.response.PatientRefDto;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Implements {@link AppointmentUseCase}. It orchestrates; the rules are the domain's
 * ({@code Appointment}, {@code AppointmentStatus}; decided: D6).
 *
 * <p>Who may touch an appointment: its patient (the owner, accepted: P21) and the doctor it is
 * addressed to. That is this service's doctor–patient rule: a doctor reaches only appointments
 * patients sent to them, and nothing else about those patients. The caller resolves to a patient or
 * a doctor through that slice's use case, which refuses an unknown caller itself
 * ({@code PATIENT_NOT_FOUND}, {@code DOCTOR_NOT_FOUND}).
 *
 * <p>{@code request} is idempotent (GUIDE §9, accepted: P44): {@link IdempotencyPort#claim} is its
 * first call, inside its transaction, and {@link IdempotencyPort#complete} its last. A replay
 * re-reads the first appointment through the patient-scoped read and writes nothing; a refusal rolls
 * the claim back with everything else, so the retry runs again.
 *
 * <p>Every change is published (GUIDE §16, accepted: P50): its event goes to the outbox through
 * {@link AppointmentChangePort} after the persistence write, in the same transaction, with the
 * appointment as the write returned it (its new version): {@code request} is {@code CREATED},
 * written before {@code complete}, so the appointment, its event and the key commit together;
 * {@code accept}, {@code decline} and {@code cancelOwn} are {@code CONFIRMED}, {@code DECLINED} and
 * {@code CANCELLED}. A refused change writes nothing and publishes nothing.
 *
 * <p>Every change is audited too (GUIDE §17, accepted: P46), through {@link AppointmentAuditPort}, after
 * the persistence write, in the same transaction: {@code request} is {@code CREATED}, the status changes
 * {@code ACCEPTED}, {@code DECLINED} and {@code CANCELLED}, each with the appointment as it was read and
 * as it was stored. A change reads the appointment with the locking read first, so a second change to it
 * waits and reads the first one's result, and the audit rows follow the order the changes commit. A
 * doctor's read of one appointment ({@code getForDoctor}) is a sensitive read: it is audited as
 * {@code VIEW_RECORD} once the appointment was found, and never when it was not.
 *
 * <p>Logs follow GUIDE §7: ids and error codes only. The reason is health data and the status is a
 * field of the record (accepted: P32); the outcome is in the message text instead.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AppointmentService implements AppointmentUseCase {

    /** What {@code complete} records the key's result as. */
    private static final String RESULT_TYPE = "appointment";

    private final PatientUseCase patientUseCase;
    private final DoctorUseCase doctorUseCase;
    private final AppointmentPersistencePort appointmentPersistencePort;
    private final AppointmentChangePort appointmentChangePort;
    private final AppointmentAuditPort appointmentAuditPort;
    private final AppointmentAuditViewMapper auditViewMapper;
    private final AppointmentResponseMapper responseMapper;
    private final Clock clock;
    private final IdempotencyPort idempotencyPort;

    @Override
    @Transactional
    public AppointmentResponseDto request(Caller caller, RequestAppointmentRequestDto request, IdempotencyKey key) {
        log.debug("Requesting appointment: doctorId={}", request.doctorId());
        try {
            Claim claim = idempotencyPort.claim(key);
            PatientRefDto patient = patientUseCase.findByIdentity(caller.userId());
            if (claim instanceof Claim.Replay replay) {
                return replay(replay, patient);
            }
            DoctorRefDto doctor = doctorUseCase.findLive(request.doctorId());
            Appointment candidate;
            try {
                candidate = Appointment.request(patient.id(), doctor.id(), request.startsAt(), request.reason(),
                        Instant.now(clock));
            } catch (AppException e) {
                log.warn("Appointment request rejected: patientId={}, doctorId={}, code={}",
                        patient.id(), doctor.id(), e.getErrorCode());
                throw e;
            }
            Appointment created = appointmentPersistencePort.create(candidate);
            appointmentChangePort.changed(created, ChangeType.CREATED);
            appointmentAuditPort.changed(null, auditViewMapper.toView(created), AuditAction.CREATED);
            AppointmentResponseDto saved = responseMapper.toDto(created);
            idempotencyPort.complete(key, RESULT_TYPE, saved.id(), 201);
            log.info("Appointment requested: id={}, patientId={}, doctorId={}", saved.id(), saved.patientId(), saved.doctorId());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Requesting appointment failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public Page<AppointmentResponseDto> listOwn(Caller caller, AppointmentStatus status, Pageable pageable) {
        log.debug("Listing own appointments: page={}, size={}", pageable.getPageNumber(), pageable.getPageSize());
        try {
            PatientRefDto patient = patientUseCase.findByIdentity(caller.userId());
            Page<AppointmentResponseDto> page = appointmentPersistencePort.findLiveByPatient(patient.id(), status, pageable)
                    .map(responseMapper::toDto);
            log.debug("Listed own appointments: count={}", page.getNumberOfElements());
            return page;
        } catch (RuntimeException e) {
            log.debug("Listing own appointments failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public AppointmentResponseDto getOwn(Caller caller, UUID id) {
        log.debug("Reading own appointment: id={}", id);
        try {
            return responseMapper.toDto(ownedBy(patientUseCase.findByIdentity(caller.userId()), id));
        } catch (RuntimeException e) {
            log.debug("Reading own appointment failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public AppointmentResponseDto cancelOwn(Caller caller, UUID id) {
        log.debug("Cancelling appointment: id={}", id);
        try {
            Appointment current = ownedByForUpdate(patientUseCase.findByIdentity(caller.userId()), id);
            AppointmentResponseDto saved = responseMapper.toDto(
                    change(current, Appointment::cancel, "cancel", AppointmentChangePort.CANCELLED,
                            AuditAction.of("CANCELLED")));
            log.info("Appointment cancelled: id={}, patientId={}", saved.id(), saved.patientId());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Cancelling appointment failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public Page<AppointmentResponseDto> listForDoctor(Caller caller, AppointmentStatus status, Pageable pageable) {
        log.debug("Listing doctor's appointments: page={}, size={}", pageable.getPageNumber(), pageable.getPageSize());
        try {
            DoctorRefDto doctor = doctorUseCase.findByIdentity(caller.userId());
            Page<AppointmentResponseDto> page = appointmentPersistencePort.findLiveByDoctor(doctor.id(), status, pageable)
                    .map(responseMapper::toDto);
            log.debug("Listed doctor's appointments: count={}", page.getNumberOfElements());
            return page;
        } catch (RuntimeException e) {
            log.debug("Listing doctor's appointments failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public AppointmentResponseDto getForDoctor(Caller caller, UUID id) {
        log.debug("Reading doctor's appointment: id={}", id);
        try {
            Appointment found = addressedTo(doctorUseCase.findByIdentity(caller.userId()), id);
            // A sensitive read, recorded once the appointment was found: a failed read leaves no row.
            appointmentAuditPort.viewed(auditViewMapper.toView(found), "VIEW_RECORD");
            return responseMapper.toDto(found);
        } catch (RuntimeException e) {
            log.debug("Reading doctor's appointment failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public AppointmentResponseDto accept(Caller caller, UUID id) {
        log.debug("Accepting appointment: id={}", id);
        try {
            Appointment current = addressedToForUpdate(doctorUseCase.findByIdentity(caller.userId()), id);
            AppointmentResponseDto saved = responseMapper.toDto(
                    change(current, Appointment::accept, "accept", AppointmentChangePort.CONFIRMED,
                            AuditAction.of("ACCEPTED")));
            log.info("Appointment confirmed: id={}, doctorId={}", saved.id(), saved.doctorId());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Accepting appointment failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    @Transactional
    public AppointmentResponseDto decline(Caller caller, UUID id) {
        log.debug("Declining appointment: id={}", id);
        try {
            Appointment current = addressedToForUpdate(doctorUseCase.findByIdentity(caller.userId()), id);
            AppointmentResponseDto saved = responseMapper.toDto(
                    change(current, Appointment::decline, "decline", AppointmentChangePort.DECLINED,
                            AuditAction.of("DECLINED")));
            log.info("Appointment declined: id={}, doctorId={}", saved.id(), saved.doctorId());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Declining appointment failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }

    /**
     * Applies the domain's step, stores it only if nobody changed the status meanwhile, then
     * publishes the stored appointment as {@code published} and audits {@code current} to it as
     * {@code audited}.
     */
    private Appointment change(Appointment current, UnaryOperator<Appointment> step, String action,
                               ChangeType published, AuditAction audited) {
        Appointment next;
        try {
            next = step.apply(current);
        } catch (AppException e) {
            log.warn("Appointment {} rejected: id={}, code={}", action, current.getId(), e.getErrorCode());
            throw e;
        }
        Appointment saved = appointmentPersistencePort.changeStatus(next, current.getStatus());
        appointmentChangePort.changed(saved, published);
        appointmentAuditPort.changed(auditViewMapper.toView(current), auditViewMapper.toView(saved), audited);
        return saved;
    }

    /** The first request's appointment as it is now, read as any read of it is; nothing is written. */
    private AppointmentResponseDto replay(Claim.Replay replay, PatientRefDto patient) {
        AppointmentResponseDto found = appointmentPersistencePort.findLiveByIdAndPatient(replay.resultId(), patient.id())
                .map(responseMapper::toDto)
                .orElseThrow(() -> {
                    log.warn("Appointment replay found no appointment: id={}, patientId={}", replay.resultId(), patient.id());
                    return new AppException(ErrorCode.APPOINTMENT_NOT_FOUND);
                });
        log.info("Appointment request replayed: id={}", found.id());
        return found;
    }

    private Appointment ownedBy(PatientRefDto patient, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndPatient(id, patient.id())
                .orElseThrow(() -> {
                    log.warn("Appointment not found for the patient: id={}, patientId={}", id, patient.id());
                    return new AppException(ErrorCode.APPOINTMENT_NOT_FOUND);
                });
    }

    /** {@link #ownedBy} with the row locked until the transaction ends: a change reads what the last one left. */
    private Appointment ownedByForUpdate(PatientRefDto patient, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndPatientForUpdate(id, patient.id())
                .orElseThrow(() -> {
                    log.warn("Appointment not found for the patient: id={}, patientId={}", id, patient.id());
                    return new AppException(ErrorCode.APPOINTMENT_NOT_FOUND);
                });
    }

    /** {@link #addressedTo} with the row locked until the transaction ends. */
    private Appointment addressedToForUpdate(DoctorRefDto doctor, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndDoctorForUpdate(id, doctor.id())
                .orElseThrow(() -> {
                    log.warn("Appointment not found for the doctor: id={}, doctorId={}", id, doctor.id());
                    return new AppException(ErrorCode.APPOINTMENT_NOT_FOUND);
                });
    }

    private Appointment addressedTo(DoctorRefDto doctor, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndDoctor(id, doctor.id())
                .orElseThrow(() -> {
                    log.warn("Appointment not found for the doctor: id={}, doctorId={}", id, doctor.id());
                    return new AppException(ErrorCode.APPOINTMENT_NOT_FOUND);
                });
    }
}
