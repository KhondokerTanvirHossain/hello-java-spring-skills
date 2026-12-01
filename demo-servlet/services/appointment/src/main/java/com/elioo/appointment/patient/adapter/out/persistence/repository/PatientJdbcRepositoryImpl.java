package com.elioo.appointment.patient.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.BaseRepositoryCustomImpl;
import com.elioo.appointment.patient.adapter.out.persistence.entity.PatientEntity;

/** Custom fragment for {@link PatientJdbcRepository}, found by its exact {@code …Impl} name. */
@Repository
public class PatientJdbcRepositoryImpl extends BaseRepositoryCustomImpl<PatientEntity> {

    public PatientJdbcRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                                     DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, PatientEntity.class, dateTimeProvider, auditor);
    }
}
