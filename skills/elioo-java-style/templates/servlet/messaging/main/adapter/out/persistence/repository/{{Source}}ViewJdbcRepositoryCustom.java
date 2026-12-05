package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.UUID;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;

/**
 * The copy's writes (spec §5.4): each one statement, conditional on the version, answering whether
 * it changed a row. Implemented by {@link {{Source}}ViewJdbcRepositoryImpl}.
 */
public interface {{Source}}ViewJdbcRepositoryCustom {

    /** Inserts the live row, or updates it when {@code row}'s source version is newer. */
    boolean upsert({{Source}}ViewEntity row);

    /** Marks the row deleted at {@code sourceVersion} and clears its data; inserts a deleted marker for a new id. */
    boolean markDeleted(UUID id, long sourceVersion);

    /** Deletes the row, only once it is marked deleted. */
    boolean removeTombstoned(UUID id);
}
