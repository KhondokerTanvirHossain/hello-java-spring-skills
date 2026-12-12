package com.elioo.appointment.integration.base;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.OwnedRepositoryCustomImpl;

/** The probe repository's fragment, named {@code <Repository>Impl} as Spring Data requires (GUIDE §9). */
@Repository
public class ProbeRepositoryImpl extends OwnedRepositoryCustomImpl<ProbeEntity> {

    public ProbeRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                               ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, ProbeEntity.class, "ownerId", dateTimeProvider, auditor);
    }
}
