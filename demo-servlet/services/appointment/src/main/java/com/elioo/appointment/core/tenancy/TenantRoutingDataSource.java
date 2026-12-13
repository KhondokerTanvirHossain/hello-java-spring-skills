package com.elioo.appointment.core.tenancy;

import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * The one {@link DataSource} the service's code sees (P51): each connection comes from the pool of one database, chosen
 * when it is taken. The database is the one {@link TenantDatabases#callOn} names; else the current tenant's placement for
 * this service's context; else the platform database, for work with no tenant. A tenant the directory does not place on a
 * database this service holds is {@code TENANT_NOT_READY}: the service cannot serve it yet. So is every tenant until the
 * directory has been read to the end of {@code platform.tenant.v1} once ({@link TenantDirectory#caughtUp()}): a placement
 * read before then may be one a later record moves or removes. Admission and the Kafka interceptor refuse such a tenant
 * first; this holds for work that binds a tenant itself, such as a job.
 */
public class TenantRoutingDataSource extends AbstractRoutingDataSource {

    private final TenantDirectory directory;
    private final TenancyProperties properties;
    private final Map<String, DataSource> byAlias;

    public TenantRoutingDataSource(Map<String, DataSource> byAlias, TenantDirectory directory, TenancyProperties properties) {
        this.byAlias = Map.copyOf(byAlias);
        this.directory = directory;
        this.properties = properties;
        setTargetDataSources(Map.copyOf(byAlias));
        setLenientFallback(false);
        afterPropertiesSet();
    }

    @Override
    protected Object determineCurrentLookupKey() {
        String named = TenantDatabases.named();
        if (named != null) {
            return named;
        }
        Optional<String> tenant = TenantContext.current();
        if (tenant.isEmpty()) {
            return properties.platformDatabase();
        }
        if (!directory.caughtUp()) {
            throw new AppException(ErrorCode.TENANT_NOT_READY);
        }
        return directory.find(tenant.get())
                .flatMap(record -> record.placementFor(properties.context()))
                .map(TenantRecord.Placement::database)
                .filter(byAlias::containsKey)
                .orElseThrow(() -> new AppException(ErrorCode.TENANT_NOT_READY));
    }
}
