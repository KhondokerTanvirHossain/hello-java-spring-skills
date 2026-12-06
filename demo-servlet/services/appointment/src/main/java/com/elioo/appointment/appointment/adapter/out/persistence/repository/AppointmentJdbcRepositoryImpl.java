package com.elioo.appointment.appointment.adapter.out.persistence.repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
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
 * The republish page locks its rows with one {@code SELECT id … FOR SHARE} on {@link JdbcClient},
 * which joins the caller's transaction, then reads them through the base layer's live read in the
 * same transaction. The doctor's locking read is the base layer's lock-then-read keyed on the doctor,
 * as {@code findOwnedForUpdate} is keyed on the patient.
 */
@Repository
public class AppointmentJdbcRepositoryImpl extends OwnedRepositoryCustomImpl<AppointmentEntity>
        implements AppointmentRepositoryCustom {

    private static final String DOCTOR = "doctorId";
    private static final String PATIENT = "patientId";
    private static final String STATUS = "status";
    private static final Sort BY_ID = Sort.by(ID);
    /** One republish page of live rows by id, locked until the caller's transaction ends (P50). */
    private static final String LOCK_PAGE = "SELECT id FROM appointment.appointment"
            + " WHERE deleted_at IS NULL AND id > :after ORDER BY id LIMIT :size FOR SHARE";

    private final JdbcClient jdbcClient;

    public AppointmentJdbcRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                                         DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, AppointmentEntity.class, PATIENT, dateTimeProvider, auditor);
        this.jdbcClient = jdbcClient;
    }

    @Override
    public Optional<AppointmentEntity> findLiveByIdAndDoctor(UUID id, UUID doctorId) {
        return selectOneLive(Criteria.where(ID).is(id).and(DOCTOR).is(doctorId));
    }

    @Override
    public Optional<AppointmentEntity> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId) {
        return lockThenRead(Criteria.where(ID).is(id).and(DOCTOR).is(doctorId), "findLiveByIdAndDoctorForUpdate");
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

    @Override
    public List<AppointmentEntity> selectLivePageAfter(UUID afterId, int size) {
        List<UUID> locked = jdbcClient.sql(LOCK_PAGE)
                .param("after", afterId)
                .param("size", size)
                .query(UUID.class)
                .list();
        return locked.isEmpty()
                ? List.of()
                : selectByCriteria(Criteria.where(ID).in(locked), PageRequest.of(0, size, BY_ID));
    }

    private static Criteria forDoctor(UUID doctorId, Criteria criteria) {
        Criteria doctor = Criteria.where(DOCTOR).is(doctorId);
        return criteria == null || criteria.isEmpty() ? doctor : doctor.and(criteria);
    }
}
