package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;

import {{root}}.core.messaging.ViewSql;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;

import reactor.core.publisher.Mono;

/**
 * Custom fragment for {@link {{Source}}ViewR2dbcRepository}: the kit's {@link ViewSql} statements on
 * {{schema}}.{{source_table}}_view, with the data columns named once.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class {{Source}}ViewR2dbcRepositoryImpl implements {{Source}}ViewR2dbcRepositoryCustom {

    private static final String TABLE = "{{schema}}.{{source_table}}_view";
    /** Every column of the copy but id, source_version and deleted. */
    private static final List<String> DATA_COLUMNS = List.of("{{owner_table}}_id", "type");
    private static final String UPSERT = ViewSql.upsert(TABLE, DATA_COLUMNS);
    private static final String MARK_DELETED = ViewSql.markDeleted(TABLE, DATA_COLUMNS);
    private static final String REMOVE_TOMBSTONED = ViewSql.removeTombstoned(TABLE);

    private final DatabaseClient databaseClient;

    public {{Source}}ViewR2dbcRepositoryImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Boolean> upsert({{Source}}ViewEntity row) {
        return databaseClient.sql(UPSERT)
                .bind("id", row.getId())
                .bind("{{owner_table}}_id", row.get{{Owner}}Id())
                .bind("type", row.getType())                     // one bind per data column
                .bind("source_version", row.getSourceVersion())
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Boolean> markDeleted(UUID id, long sourceVersion) {
        return databaseClient.sql(MARK_DELETED)
                .bind("id", id)
                .bind("source_version", sourceVersion)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Boolean> removeTombstoned(UUID id) {
        return databaseClient.sql(REMOVE_TOMBSTONED)
                .bind("id", id)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }
}
