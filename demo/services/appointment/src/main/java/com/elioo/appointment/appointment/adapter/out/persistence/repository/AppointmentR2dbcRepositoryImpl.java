package com.elioo.appointment.appointment.adapter.out.persistence.repository;

import java.util.Map;
import java.util.UUID;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.core.base.OwnedRepositoryCustomImpl;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Custom fragment for {@link AppointmentR2dbcRepository}, found by its exact {@code …Impl} name. The
 * owner is the patient; the doctor's reads and the status change reuse the base layer's live-row
 * filter and audit stamping.
 */
@Repository
public class AppointmentR2dbcRepositoryImpl extends OwnedRepositoryCustomImpl<AppointmentEntity>
        implements AppointmentRepositoryCustom {

    private static final String DOCTOR = "doctorId";
    private static final String PATIENT = "patientId";
    private static final String STATUS = "status";

    public AppointmentR2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                          ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, AppointmentEntity.class, PATIENT, dateTimeProvider, auditor);
    }

    @Override
    public Mono<AppointmentEntity> findLiveByIdAndDoctor(UUID id, UUID doctorId) {
        return selectOneLive(Criteria.where(ID).is(id).and(DOCTOR).is(doctorId));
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

    private static Criteria forDoctor(UUID doctorId, Criteria criteria) {
        Criteria doctor = Criteria.where(DOCTOR).is(doctorId);
        return criteria == null || criteria.isEmpty() ? doctor : doctor.and(criteria);
    }
}
