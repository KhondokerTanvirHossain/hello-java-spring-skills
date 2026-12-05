package {{root}}.{{feature}}.adapter.out.persistence.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import {{root}}.core.messaging.ViewSql;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;

/**
 * Custom fragment for {@link {{Source}}ViewJdbcRepository}: the kit's {@link ViewSql} statements on
 * {{schema}}.{{source_table}}_view, with the data columns named once.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class {{Source}}ViewJdbcRepositoryImpl implements {{Source}}ViewJdbcRepositoryCustom {

    private static final String TABLE = "{{schema}}.{{source_table}}_view";
    /** Every column of the copy but id, source_version and deleted. */
    private static final List<String> DATA_COLUMNS = List.of("{{owner_table}}_id", "type");
    private static final String UPSERT = ViewSql.upsert(TABLE, DATA_COLUMNS);
    private static final String MARK_DELETED = ViewSql.markDeleted(TABLE, DATA_COLUMNS);
    private static final String REMOVE_TOMBSTONED = ViewSql.removeTombstoned(TABLE);

    private final JdbcClient jdbcClient;

    public {{Source}}ViewJdbcRepositoryImpl(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public boolean upsert({{Source}}ViewEntity row) {
        return jdbcClient.sql(UPSERT)
                .param("id", row.getId())
                .param("{{owner_table}}_id", row.get{{Owner}}Id())
                .param("type", row.getType())                    // one param per data column
                .param("source_version", row.getSourceVersion())
                .update() > 0;
    }

    @Override
    public boolean markDeleted(UUID id, long sourceVersion) {
        return jdbcClient.sql(MARK_DELETED)
                .param("id", id)
                .param("source_version", sourceVersion)
                .update() > 0;
    }

    @Override
    public boolean removeTombstoned(UUID id) {
        return jdbcClient.sql(REMOVE_TOMBSTONED)
                .param("id", id)
                .update() > 0;
    }
}
