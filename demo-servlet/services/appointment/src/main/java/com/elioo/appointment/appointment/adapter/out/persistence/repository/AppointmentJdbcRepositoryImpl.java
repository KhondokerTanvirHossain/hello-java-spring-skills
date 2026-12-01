package com.elioo.appointment.appointment.adapter.out.persistence.repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.core.base.OwnedRepositoryCustomImpl;

/**
 * Custom fragment for {@link AppointmentJdbcRepository}, found by its exact {@code …Impl} name. The
 * owner is the patient; the doctor's reads and the status change reuse the base layer's live-row
 * filter and audit stamping. The status change is one {@code UPDATE … WHERE id AND patient_id AND
 * doctor_id AND status = <the status read> AND deleted_at IS NULL} through the base layer's
 * {@code updateMatching}: a compare-and-set, so of two changes from the same read only one lands.
 */
@Repository
public class AppointmentJdbcRepositoryImpl extends OwnedRepositoryCustomImpl<AppointmentEntity>
        implements AppointmentRepositoryCustom {

    private static final String DOCTOR = "doctorId";
    private static final String PATIENT = "patientId";
    private static final String STATUS = "status";

    public AppointmentJdbcRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                                         DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, AppointmentEntity.class, PATIENT, dateTimeProvider, auditor);
    }

    @Override
    public Optional<AppointmentEntity> findLiveByIdAndDoctor(UUID id, UUID doctorId) {
        return selectOneLive(Criteria.where(ID).is(id).and(DOCTOR).is(doctorId));
    }

    @Override
    public List<AppointmentEntity> selectForDoctor(UUID doctorId, Criteria criteria, Pageable pageable) {
        return selectByCriteria(forDoctor(doctorId, criteria), pageable);
    }

    @Override
    public long countForDoctor(UUID doctorId, Criteria criteria) {
        return countByCriteria(forDoctor(doctorId, criteria));
    }

    @Override
    public AppointmentEntity changeStatus(UUID id, UUID patientId, UUID doctorId, String from, String to) {
        // Every condition is property = value joined with AND: the only match updateMatching takes.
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
