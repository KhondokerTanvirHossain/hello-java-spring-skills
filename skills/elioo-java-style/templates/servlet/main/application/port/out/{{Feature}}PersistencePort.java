package {{root}}.{{feature}}.application.port.out;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

/** Storage for {{Feature}} (GUIDE §9). Speaks domain types; every read is scoped to an owner. */
public interface {{Feature}}PersistencePort {

    {{Feature}} create({{Feature}} {{featureCamel}});

    /** One page of the {{owner}}'s live records of one type, with the total for the page metadata. */
    Page<{{Feature}}> findLiveBy{{Owner}}IdAndType(UUID {{ownerCamel}}Id, {{Feature}}Type type, Pageable pageable);

    /** Empty when the id does not exist, is deleted, or belongs to another {{owner}}. */
    Optional<{{Feature}}> findLiveByIdAnd{{Owner}}Id(UUID id, UUID {{ownerCamel}}Id);
}
