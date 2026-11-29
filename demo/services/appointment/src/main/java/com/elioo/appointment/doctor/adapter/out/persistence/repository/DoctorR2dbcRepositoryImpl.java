package com.elioo.appointment.doctor.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.BaseRepositoryCustomImpl;
import com.elioo.appointment.doctor.adapter.out.persistence.entity.DoctorEntity;

/** Custom fragment for {@link DoctorR2dbcRepository}, found by its exact {@code …Impl} name. */
@Repository
public class DoctorR2dbcRepositoryImpl extends BaseRepositoryCustomImpl<DoctorEntity> {

    public DoctorR2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                     ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, DoctorEntity.class, dateTimeProvider, auditor);
    }
}
