package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.UUID;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;

import reactor.core.publisher.Mono;

/**
 * The copy's writes (spec §5.4): each one statement, conditional on the version, answering whether
 * it changed a row. Implemented by {@link {{Source}}ViewR2dbcRepositoryImpl}.
 */
public interface {{Source}}ViewR2dbcRepositoryCustom {

    /** Inserts the live row, or updates it when {@code row}'s source version is newer. */
    Mono<Boolean> upsert({{Source}}ViewEntity row);

    /** Marks the row deleted at {@code sourceVersion} and clears its data; inserts a deleted marker for a new id. */
    Mono<Boolean> markDeleted(UUID id, long sourceVersion);

    /** Deletes the row, only once it is marked deleted. */
    Mono<Boolean> removeTombstoned(UUID id);
}
