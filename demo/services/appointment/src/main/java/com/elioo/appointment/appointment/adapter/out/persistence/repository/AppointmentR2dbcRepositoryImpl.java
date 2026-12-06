package com.elioo.appointment.appointment.adapter.out.persistence.repository;

import java.util.Map;
import java.util.UUID;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.domain.Sort;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.core.base.OwnedRepositoryCustomImpl;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Custom fragment for {@link AppointmentR2dbcRepository}, found by its exact {@code …Impl} name. The
 * owner is the patient; the doctor's reads and the status change reuse the base layer's live-row
 * filter and audit stamping. The republish page locks its rows with one {@code SELECT id … FOR SHARE}
 * on the template's {@link DatabaseClient}, which joins the reactive transaction, then reads them
 * through the base layer's live read in the same transaction. The doctor's locking read is the base
 * layer's lock-then-read keyed on the doctor, as {@code findOwnedForUpdate} is keyed on the patient.
 */
@Repository
public class AppointmentR2dbcRepositoryImpl extends OwnedRepositoryCustomImpl<AppointmentEntity>
        implements AppointmentRepositoryCustom {

    private static final String DOCTOR = "doctorId";
    private static final String PATIENT = "patientId";
    private static final String STATUS = "status";
    private static final Sort BY_ID = Sort.by(ID);
    /** One republish page of live rows by id, locked until the caller's transaction ends (P50). */
    private static final String LOCK_PAGE = "SELECT id FROM appointment.appointment"
            + " WHERE deleted_at IS NULL AND id > :after ORDER BY id LIMIT :size FOR SHARE";

    private final DatabaseClient databaseClient;

    public AppointmentR2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                          ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, AppointmentEntity.class, PATIENT, dateTimeProvider, auditor);
        this.databaseClient = entityTemplate.getDatabaseClient();
    }

    @Override
    public Mono<AppointmentEntity> findLiveByIdAndDoctor(UUID id, UUID doctorId) {
        return selectOneLive(Criteria.where(ID).is(id).and(DOCTOR).is(doctorId));
    }

    @Override
    public Mono<AppointmentEntity> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId) {
        return lockThenRead("findLiveByIdAndDoctorForUpdate", id, DOCTOR, doctorId);
    }

    @Override
    public Flux<AppointmentEntity> selectForDoctor(UUID doctorId, Criteria criteria, Pageable pageable) {
        return selectByCriteria(forDoctor(doctorId, criteria), pageable);
    }

    @Override
    public Mono<Long> countForDoctor(UUID doctorId, Criteria criteria) {
        return countByCriteria(forDoctor(doctorId, criteria));
    }

    @Override
    public Mono<AppointmentEntity> changeStatus(UUID id, UUID patientId, UUID doctorId, String from, String to) {
        Criteria stillAsRead = Criteria.where(ID).is(id)
                .and(PATIENT).is(patientId)
                .and(DOCTOR).is(doctorId)
                .and(STATUS).is(from);
        return updateMatching(stillAsRead, id, Map.of(STATUS, to));
    }

    @Override
    public Flux<AppointmentEntity> selectLivePageAfter(UUID afterId, int size) {
        return databaseClient.sql(LOCK_PAGE)
                .bind("after", afterId)
                .bind("size", size)
                .map(row -> row.get(ID, UUID.class))
                .all()
                .collectList()
                .flatMapMany(locked -> locked.isEmpty()
                        ? Flux.<AppointmentEntity>empty()
                        : selectByCriteria(Criteria.where(ID).in(locked), PageRequest.of(0, size, BY_ID)));
    }

    private static Criteria forDoctor(UUID doctorId, Criteria criteria) {
        Criteria doctor = Criteria.where(DOCTOR).is(doctorId);
        return criteria == null || criteria.isEmpty() ? doctor : doctor.and(criteria);
    }
}
