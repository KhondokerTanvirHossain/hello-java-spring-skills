package com.elioo.appointment.core.tenancy;

import java.util.Map;

import org.springframework.r2dbc.connection.lookup.AbstractRoutingConnectionFactory;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;

/**
 * The one {@link ConnectionFactory} the service's code sees (P51): each connection comes from the pool of one database,
 * chosen when it is taken, from the subscriber's Reactor context. The database is the one {@link TenantDatabases#on}
 * names; else the current tenant's placement for this service's context; else the platform database, for work with no
 * tenant. A tenant the directory does not place on a database this service holds is {@code TENANT_NOT_READY}: the
 * service cannot serve it yet. So is every tenant until the directory has been read to the end of
 * {@code platform.tenant.v1} once ({@link TenantDirectory#caughtUp()}): a placement read before then may be one a later
 * record moves or removes. Admission and the Kafka interceptor refuse such a tenant first; this holds for work that binds
 * a tenant itself, such as a job.
 */
public class TenantRoutingConnectionFactory extends AbstractRoutingConnectionFactory {

    private final TenantDirectory directory;
    private final TenancyProperties properties;
    private final Map<String, ConnectionFactory> byAlias;

    public TenantRoutingConnectionFactory(Map<String, ConnectionFactory> byAlias, TenantDirectory directory,
            TenancyProperties properties) {
        this.byAlias = Map.copyOf(byAlias);
        this.directory = directory;
        this.properties = properties;
        setTargetConnectionFactories(this.byAlias);
        // Never chosen (every lookup names an alias); it answers getMetadata.
        setDefaultTargetConnectionFactory(this.byAlias.get(properties.platformDatabase()));
        setLenientFallback(false);
        afterPropertiesSet();
    }

    @Override
    protected Mono<Object> determineCurrentLookupKey() {
        return Mono.deferContextual(context -> TenantDatabases.named(context)
                .map(alias -> Mono.<Object>just(alias))
                .orElseGet(() -> TenantContext.current().flatMap(tenant -> tenant.isEmpty()
                        ? Mono.<Object>just(properties.platformDatabase())
                        : placement(tenant.get()))));
    }

    private Mono<Object> placement(String tenant) {
        if (!directory.caughtUp()) {
            return Mono.error(new AppException(ErrorCode.TENANT_NOT_READY));
        }
        return directory.find(tenant)
                .flatMap(record -> record.placementFor(properties.context()))
                .map(TenantRecord.Placement::database)
                .filter(byAlias::containsKey)
                .<Mono<Object>>map(Mono::just)
                .orElseGet(() -> Mono.error(new AppException(ErrorCode.TENANT_NOT_READY)));
    }
}
