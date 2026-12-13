package com.elioo.audit.store;

import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@link KnownTenants} read from the database at each question, with no cache: a tenant whose first record arrived a
 * moment ago is known at once. One read of {@code stream_head} (a row a stream, kept when retention drops the rows), the
 * activity records' tenant index and the removal marker's key; asked once per console request that names a tenant.
 */
public class JdbcKnownTenants implements KnownTenants {

    private final JdbcClient db;

    public JdbcKnownTenants(JdbcClient db) {
        this.db = Objects.requireNonNull(db, "db");
    }

    @Override
    public boolean contains(String slug) {
        return db.sql("""
                        SELECT EXISTS (SELECT 1 FROM audit.stream_head WHERE starts_with(stream, :prefix))
                            OR EXISTS (SELECT 1 FROM audit.activity_record WHERE tenant_id = :tenant)
                            OR EXISTS (SELECT 1 FROM audit.removed_tenant WHERE tenant_id = :tenant)""")
                .param("prefix", slug + "/")
                .param("tenant", slug)
                .query(Boolean.class)
                .single();
    }
}
