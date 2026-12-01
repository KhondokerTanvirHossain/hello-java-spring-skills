package com.elioo.appointment.doctor.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.BaseRepositoryCustomImpl;
import com.elioo.appointment.doctor.adapter.out.persistence.entity.DoctorEntity;

/** Custom fragment for {@link DoctorJdbcRepository}, found by its exact {@code …Impl} name. */
@Repository
public class DoctorJdbcRepositoryImpl extends BaseRepositoryCustomImpl<DoctorEntity> {

    public DoctorJdbcRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                                     DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, DoctorEntity.class, dateTimeProvider, auditor);
    }
}
