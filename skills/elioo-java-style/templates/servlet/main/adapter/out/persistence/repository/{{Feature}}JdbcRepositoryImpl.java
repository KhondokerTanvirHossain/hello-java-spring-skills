package {{root}}.{{feature}}.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import {{root}}.core.base.OwnedRepositoryCustomImpl;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;

/**
 * Custom fragment for {@link {{Feature}}JdbcRepository}.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class {{Feature}}JdbcRepositoryImpl extends OwnedRepositoryCustomImpl<{{Feature}}Entity> {

    public {{Feature}}JdbcRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                                         DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, {{Feature}}Entity.class, "{{ownerCamel}}Id", dateTimeProvider, auditor);
    }
}
