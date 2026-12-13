package com.elioo.flags.store;

import java.util.List;

import org.ff4j.property.Property;
import org.ff4j.springjdbc.store.rowmapper.CustomPropertyRowMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * One service's share of the property store (§5.2, F96), in one query: the properties named {@code <service>.*}, its
 * switches, and the tenant overrides ({@code tenant.<slug>.<feature>}) of the features in its group. That is what the
 * kit's {@code FlagDocument.forService} keeps of the whole store. The whole store grows with every service's switches
 * and every tenant's overrides, so read whole on every poll it outgrows the clients' 1 MB cap at a few thousand
 * overrides; one service's share grows only with its own.
 *
 * <p>Rows are mapped by ff4j's own row mapper, so a property reads exactly as the property store reads it.
 */
@Component
public class ServiceProperties {

    /**
     * A tenant override names its feature after the slug, which holds no dot ({@code TenantOverrides.SLUG}), so the
     * feature is everything after the second dot: the same split as the kit's {@code TenantFlagProperty.featureOf}.
     * {@code starts_with} rather than {@code LIKE}: a service name may hold {@code _}, which {@code LIKE} reads as any
     * character. Only a {@code tenant.} row goes through the pattern: the service's own switches never do.
     */
    private static final String SQL = """
            SELECT p.PROPERTY_ID, p.CLAZZ, p.CURRENTVALUE, p.DESCRIPTION, p.FIXEDVALUES
            FROM flags.FF4J_PROPERTIES p
            WHERE starts_with(p.PROPERTY_ID, :prefix)
               OR (starts_with(p.PROPERTY_ID, 'tenant.')
                   AND substring(p.PROPERTY_ID FROM '^tenant\\.[^.]+\\.(.+)$') IN (
                       SELECT f.FEAT_UID FROM flags.FF4J_FEATURES f WHERE f.GROUPNAME = :service))
            ORDER BY p.PROPERTY_ID
            """;

    private static final RowMapper<Property<?>> ROW = new CustomPropertyRowMapper();

    private final JdbcClient jdbc;

    public ServiceProperties(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The service's switches and its features' tenant overrides, by name; empty for a service with none. */
    public List<Property<?>> of(String service) {
        return jdbc.sql(SQL)
                .param("prefix", service + ".")
                .param("service", service)
                .query(ROW)
                .list();
    }
}
