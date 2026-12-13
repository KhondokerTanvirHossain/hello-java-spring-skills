package com.elioo.appointment.integration.base;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.OwnedRepositoryCustomImpl;

/** The published probe repository's fragment, named {@code <Repository>Impl} as Spring Data requires (GUIDE §9). */
@Repository
public class PublishedProbeRepositoryImpl extends OwnedRepositoryCustomImpl<PublishedProbeEntity> {

    public PublishedProbeRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                        ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, PublishedProbeEntity.class, "ownerId", dateTimeProvider, auditor);
    }
}
