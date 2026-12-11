package com.elioo.appointment.appointment.application.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.appointment.application.mapper.AppointmentAuditViewMapper;
import com.elioo.appointment.appointment.application.mapper.AppointmentResponseMapper;
import com.elioo.appointment.appointment.application.port.in.AppointmentUseCase;
import com.elioo.appointment.appointment.application.port.in.dto.request.RequestAppointmentRequestDto;
import com.elioo.appointment.appointment.application.port.in.dto.response.AppointmentPageDto;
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
import reactor.core.publisher.Mono;

/**
 * Implements {@link AppointmentUseCase}. It orchestrates; the rules are the domain's
 * ({@code Appointment}, {@code AppointmentStatus}; decided: D6).
 *
 * <p>Who may touch an appointment: its patient (the owner, accepted: P21) and the doctor it is
 * addressed to. That is this service's doctor–patient rule: a doctor reaches only appointments
 * patients sent to them, and nothing else about those patients.
 *
 * <p>{@code request} is idempotent (GUIDE §9, accepted: P44): one chain in one reactive transaction,
 * {@link IdempotencyPort#claim} first and {@link IdempotencyPort#complete} last. A replay re-reads
 * the first appointment through the patient-scoped read and writes nothing; a refusal, or a client
 * that disconnects and cancels the chain, rolls the claim back with everything else, so the retry
 * runs again.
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
    public Mono<AppointmentResponseDto> request(Caller caller, RequestAppointmentRequestDto request, IdempotencyKey key) {
        log.debug("Requesting appointment: doctorId={}", request.doctorId());
        return idempotencyPort.claim(key)
                .flatMap(claim -> claim instanceof Claim.Replay replay
                        ? resolvePatient(caller).flatMap(patient -> replay(replay, patient))
                        : book(caller, request, key))
                .doOnError(e -> log.debug("Requesting appointment failed: error={}", ErrorCodes.of(e)));
    }

    /** Books and publishes the appointment, then records it as the key's result, last, in the same transaction. */
    private Mono<AppointmentResponseDto> book(Caller caller, RequestAppointmentRequestDto request, IdempotencyKey key) {
        return resolvePatient(caller)
                .zipWith(resolveDoctorById(request.doctorId()))
                .flatMap(both -> {
                    PatientRefDto patient = both.getT1();
                    DoctorRefDto doctor = both.getT2();
                    Appointment candidate;
                    try {
                        candidate = Appointment.request(patient.id(), doctor.id(), request.startsAt(), request.reason(),
                                Instant.now(clock));
                    } catch (AppException e) {
                        log.warn("Appointment request rejected: patientId={}, doctorId={}, code={}",
                                patient.id(), doctor.id(), e.getErrorCode());
                        return Mono.<Appointment>error(e);
                    }
                    return appointmentPersistencePort.create(candidate)
                            .flatMap(created -> appointmentChangePort.changed(created, ChangeType.CREATED)
                                    .then(appointmentAuditPort.changed(null, auditViewMapper.toView(created), AuditAction.CREATED))
                                    .thenReturn(created));
                })
                .map(responseMapper::toDto)
                .flatMap(saved -> idempotencyPort.complete(key, RESULT_TYPE, saved.id(), 201).thenReturn(saved))
                .doOnSuccess(saved -> log.info("Appointment requested: id={}, patientId={}, doctorId={}",
                        saved.id(), saved.patientId(), saved.doctorId()));
    }

    /** The first request's appointment as it is now, read as any read of it is; nothing is written. */
    private Mono<AppointmentResponseDto> replay(Claim.Replay replay, PatientRefDto patient) {
        return appointmentPersistencePort.findLiveByIdAndPatient(replay.resultId(), patient.id())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Appointment replay found no appointment: id={}, patientId={}", replay.resultId(), patient.id());
                    return Mono.error(new AppException(ErrorCode.APPOINTMENT_NOT_FOUND));
                }))
                .map(responseMapper::toDto)
                .doOnSuccess(found -> log.info("Appointment request replayed: id={}", found.id()));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<AppointmentPageDto> listOwn(Caller caller, AppointmentStatus status, int page, int size) {
        log.debug("Listing own appointments: page={}, size={}", page, size);
        return resolvePatient(caller)
                .flatMap(patient -> appointmentPersistencePort.findLiveByPatient(patient.id(), status, page, size)
                        .map(responseMapper::toDto)
                        .collectList()
                        .zipWith(appointmentPersistencePort.countLiveByPatient(patient.id(), status), AppointmentPageDto::new))
                .doOnSuccess(found -> log.debug("Listed own appointments: count={}", found.items().size()))
                .doOnError(e -> log.debug("Listing own appointments failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<AppointmentResponseDto> getOwn(Caller caller, UUID id) {
        log.debug("Reading own appointment: id={}", id);
        return resolvePatient(caller)
                .flatMap(patient -> ownedBy(patient, id))
                .map(responseMapper::toDto)
                .doOnError(e -> log.debug("Reading own appointment failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<AppointmentResponseDto> cancelOwn(Caller caller, UUID id) {
        log.debug("Cancelling appointment: id={}", id);
        return resolvePatient(caller)
                .flatMap(patient -> ownedByForUpdate(patient, id))
                .flatMap(current -> change(current, Appointment::cancel, "cancel", AppointmentChangePort.CANCELLED,
                        AuditAction.of("CANCELLED")))
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Appointment cancelled: id={}, patientId={}", saved.id(), saved.patientId()))
                .doOnError(e -> log.debug("Cancelling appointment failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    @Override
    @Transactional(readOnly = true)
    public Mono<AppointmentPageDto> listForDoctor(Caller caller, AppointmentStatus status, int page, int size) {
        log.debug("Listing doctor's appointments: page={}, size={}", page, size);
        return resolveCallingDoctor(caller)
                .flatMap(doctor -> appointmentPersistencePort.findLiveByDoctor(doctor.id(), status, page, size)
                        .map(responseMapper::toDto)
                        .collectList()
                        .zipWith(appointmentPersistencePort.countLiveByDoctor(doctor.id(), status), AppointmentPageDto::new))
                .doOnSuccess(found -> log.debug("Listed doctor's appointments: count={}", found.items().size()))
                .doOnError(e -> log.debug("Listing doctor's appointments failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<AppointmentResponseDto> getForDoctor(Caller caller, UUID id) {
        log.debug("Reading doctor's appointment: id={}", id);
        return resolveCallingDoctor(caller)
                .flatMap(doctor -> addressedTo(doctor, id))
                // A sensitive read, recorded once the appointment was found: a failed read leaves no row.
                .flatMap(found -> appointmentAuditPort.viewed(auditViewMapper.toView(found), "VIEW_RECORD").thenReturn(found))
                .map(responseMapper::toDto)
                .doOnError(e -> log.debug("Reading doctor's appointment failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<AppointmentResponseDto> accept(Caller caller, UUID id) {
        log.debug("Accepting appointment: id={}", id);
        return resolveCallingDoctor(caller)
                .flatMap(doctor -> addressedToForUpdate(doctor, id))
                .flatMap(current -> change(current, Appointment::accept, "accept", AppointmentChangePort.CONFIRMED,
                        AuditAction.of("ACCEPTED")))
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Appointment confirmed: id={}, doctorId={}", saved.id(), saved.doctorId()))
                .doOnError(e -> log.debug("Accepting appointment failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    @Override
    @Transactional
    public Mono<AppointmentResponseDto> decline(Caller caller, UUID id) {
        log.debug("Declining appointment: id={}", id);
        return resolveCallingDoctor(caller)
                .flatMap(doctor -> addressedToForUpdate(doctor, id))
                .flatMap(current -> change(current, Appointment::decline, "decline", AppointmentChangePort.DECLINED,
                        AuditAction.of("DECLINED")))
                .map(responseMapper::toDto)
                .doOnSuccess(saved -> log.info("Appointment declined: id={}, doctorId={}", saved.id(), saved.doctorId()))
                .doOnError(e -> log.debug("Declining appointment failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    /**
     * Applies the domain's step, stores it only if nobody changed the status meanwhile, then
     * publishes the stored appointment as {@code published} and audits {@code current} to it as
     * {@code audited}.
     */
    private Mono<Appointment> change(Appointment current, UnaryOperator<Appointment> step, String action,
                                     ChangeType published, AuditAction audited) {
        Appointment next;
        try {
            next = step.apply(current);
        } catch (AppException e) {
            log.warn("Appointment {} rejected: id={}, code={}", action, current.getId(), e.getErrorCode());
            return Mono.error(e);
        }
        return appointmentPersistencePort.changeStatus(next, current.getStatus())
                .flatMap(saved -> appointmentChangePort.changed(saved, published)
                        .then(appointmentAuditPort.changed(auditViewMapper.toView(current), auditViewMapper.toView(saved), audited))
                        .thenReturn(saved));
    }

    private Mono<Appointment> ownedBy(PatientRefDto patient, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndPatient(id, patient.id())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Appointment not found for the patient: id={}, patientId={}", id, patient.id());
                    return Mono.error(new AppException(ErrorCode.APPOINTMENT_NOT_FOUND));
                }));
    }

    /** {@link #ownedBy} with the row locked until the transaction ends: a change reads what the last one left. */
    private Mono<Appointment> ownedByForUpdate(PatientRefDto patient, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndPatientForUpdate(id, patient.id())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Appointment not found for the patient: id={}, patientId={}", id, patient.id());
                    return Mono.error(new AppException(ErrorCode.APPOINTMENT_NOT_FOUND));
                }));
    }

    /** {@link #addressedTo} with the row locked until the transaction ends. */
    private Mono<Appointment> addressedToForUpdate(DoctorRefDto doctor, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndDoctorForUpdate(id, doctor.id())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Appointment not found for the doctor: id={}, doctorId={}", id, doctor.id());
                    return Mono.error(new AppException(ErrorCode.APPOINTMENT_NOT_FOUND));
                }));
    }

    private Mono<Appointment> addressedTo(DoctorRefDto doctor, UUID id) {
        return appointmentPersistencePort.findLiveByIdAndDoctor(id, doctor.id())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Appointment not found for the doctor: id={}, doctorId={}", id, doctor.id());
                    return Mono.error(new AppException(ErrorCode.APPOINTMENT_NOT_FOUND));
                }));
    }

    private Mono<PatientRefDto> resolvePatient(Caller caller) {
        return patientUseCase.findByIdentity(caller.userId())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Patient profile not found for the caller");
                    return Mono.error(new AppException(ErrorCode.PATIENT_NOT_FOUND));
                }));
    }

    private Mono<DoctorRefDto> resolveCallingDoctor(Caller caller) {
        return doctorUseCase.findByIdentity(caller.userId())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Doctor profile not found for the caller");
                    return Mono.error(new AppException(ErrorCode.DOCTOR_NOT_FOUND));
                }));
    }

    private Mono<DoctorRefDto> resolveDoctorById(UUID doctorId) {
        return doctorUseCase.findLive(doctorId)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Requested doctor not found: doctorId={}", doctorId);
                    return Mono.error(new AppException(ErrorCode.DOCTOR_NOT_FOUND));
                }));
    }
}
