package com.elioo.appointment.integration.base;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.elioo.appointment.core.base.OwnedRepositoryCustomImpl;

/** The probe repository's fragment, named {@code <Repository>Impl} as Spring Data requires (GUIDE §9). */
@Repository
public class ProbeRepositoryImpl extends OwnedRepositoryCustomImpl<ProbeEntity> {

    public ProbeRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                               DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, ProbeEntity.class, "ownerId", dateTimeProvider, auditor);
    }
}
