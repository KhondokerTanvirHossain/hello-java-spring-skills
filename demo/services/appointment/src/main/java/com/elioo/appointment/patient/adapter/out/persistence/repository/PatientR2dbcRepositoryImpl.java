package com.elioo.appointment.patient.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.BaseRepositoryCustomImpl;
import com.elioo.appointment.patient.adapter.out.persistence.entity.PatientEntity;

/** Custom fragment for {@link PatientR2dbcRepository}, found by its exact {@code …Impl} name. */
@Repository
public class PatientR2dbcRepositoryImpl extends BaseRepositoryCustomImpl<PatientEntity> {

    public PatientR2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                      ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, PatientEntity.class, dateTimeProvider, auditor);
    }
}
