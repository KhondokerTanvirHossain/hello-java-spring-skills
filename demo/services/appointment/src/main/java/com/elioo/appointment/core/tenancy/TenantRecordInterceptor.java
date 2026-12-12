package com.elioo.appointment.core.tenancy;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.listener.RecordInterceptor;

import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.EventKey;
import com.elioo.appointment.core.messaging.InvalidEventException;
import com.elioo.appointment.core.messaging.MissingTenantException;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Every record a listener of a service with tenancy gets is applied in the tenant its {@code tenant-id} header names
 * (P51, T§5.7): the header's slug is bound ({@link TenantContext#open}) on the container's thread before the listener
 * runs, so the use case's transaction is that tenant's, and unbound once the record is done ({@link #afterRecord}). On
 * the reactive stack the listener blocks on its use case, and {@code block()} carries the bound tenant into the Reactor
 * context. A record with no {@code tenant-id}, or one that is no slug, is refused with
 * {@link MissingTenantException}: the container hands it to the error handler, which sends it to the dead-letter topic
 * at once ({@code DeadLetters}).
 *
 * <p>A record whose key is an {@link EventKey} naming another tenant than the header is refused with
 * {@link TenantKeyMismatchException}, dead-lettered the same way; a key of any other form (a bare id, the audit trail's
 * {@code <slug>:<entityType>:<id>}) is not compared. A tenant the directory holds as {@code removed} is refused with
 * {@link RemovedTenantException}, dead-lettered the
 * same way: it will never be served again, so retrying it in place would stall the partition for every tenant.
 *
 * <p>A record that passes those checks is still refused, with {@code TENANT_NOT_READY}, which the error handler retries
 * in place ({@code TransientFailures}), pausing the partition, until the record can be placed, whatever the isolation
 * (a {@code removed} tenant is dead-lettered whether or not the directory has caught up: that status is final):
 * <ul>
 *   <li>while the directory has not been read to the end of {@code platform.tenant.v1} once
 *       ({@link TenantDirectory#caughtUp()}): the listeners start with the service, before the directory is read, and a
 *       record held as {@code active} may be one whose {@code removed} record is still to come;</li>
 *   <li>for a tenant the directory does not hold: with {@code isolation=schema} it has no placement yet, and with
 *       {@code isolation=rls} (R20), where nothing places a tenant, the record would otherwise be written to the shared
 *       tables under a tenant the service does not know.</li>
 * </ul>
 * The listener never runs for a refused record. Registered on every listener container factory by
 * {@code TenancyConfig}, before any interceptor of the service's own.
 *
 * <p>A record of a platform topic ({@value #PLATFORM_TOPIC_PREFIX}*, such as {@code platform.tenant.v1}) is passed on
 * unchanged, with no tenant bound and none of these checks: platform topics carry records about tenants, not data in
 * one. Its {@code tenant-id} names the tenant the record is about, which may be one the directory holds as removed (the
 * analytics service's {@code TenantRemovedListener} reads exactly that record), and a listener of a platform topic
 * writes in no tenant's transaction.
 */
public final class TenantRecordInterceptor implements RecordInterceptor<String, String> {

    /** The prefix of the platform's topics, whose records are about tenants and are bound to none. */
    public static final String PLATFORM_TOPIC_PREFIX = "platform.";

    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");

    /** The binding of the record in flight on this container thread, closed when the record is done. */
    private final ThreadLocal<TenantContext.Scope> bound = new ThreadLocal<>();
    private final Supplier<TenantDirectory> directory;

    /**
     * @param directory the tenant directory, asked on each record (a post-processor makes this interceptor before the
     *                  directory exists)
     */
    public TenantRecordInterceptor(Supplier<TenantDirectory> directory) {
        this.directory = directory;
    }

    /**
     * Binds the record's tenant; a record of a platform topic is returned as it is, bound to no tenant.
     *
     * @throws MissingTenantException the record has no {@code tenant-id} header, or it is not a slug
     * @throws TenantKeyMismatchException the record's key is {@code <slug>:<uuid>} with another slug than the header's
     * @throws RemovedTenantException  the directory holds the record's tenant as {@code removed}
     * @throws AppException             {@code TENANT_NOT_READY}: the directory has not caught up, or does not hold the
     *                                  record's tenant
     */
    @Override
    public ConsumerRecord<String, String> intercept(ConsumerRecord<String, String> record,
            Consumer<String, String> consumer) {
        unbind();
        if (record.topic().startsWith(PLATFORM_TOPIC_PREFIX)) {
            return record;
        }
        Header header = record.headers().lastHeader(CloudEventHeaders.TENANT_ID);
        String tenant = header == null || header.value() == null ? null
                : new String(header.value(), StandardCharsets.UTF_8);
        if (tenant == null || !SLUG.matcher(tenant).matches()) {
            throw new MissingTenantException();
        }
        String keyTenant = keyTenantOf(record.key());
        if (keyTenant != null && !keyTenant.equals(tenant)) {
            throw new TenantKeyMismatchException();
        }
        TenantDirectory tenants = directory.get();
        Optional<TenantRecord> known = tenants.find(tenant);
        if (known.filter(held -> held.status() == TenantStatus.REMOVED).isPresent()) {
            throw new RemovedTenantException();
        }
        if (!tenants.caughtUp() || known.isEmpty()) {
            throw new AppException(ErrorCode.TENANT_NOT_READY);
        }
        bound.set(TenantContext.open(tenant));
        return record;
    }

    /** The tenant a key names when it is an {@link EventKey} ({@code <slug>:<uuid>}); null for any other key. */
    private static String keyTenantOf(String key) {
        try {
            return EventKey.parse(key).tenantId();
        } catch (InvalidEventException notAnEventKey) {
            return null;
        }
    }

    /** The record is done, applied or not: its tenant is unbound (a platform topic's record bound none). */
    @Override
    public void afterRecord(ConsumerRecord<String, String> record, Consumer<String, String> consumer) {
        unbind();
    }

    /** The container's thread ends: nothing stays bound on it. */
    @Override
    public void clearThreadState(Consumer<?, ?> consumer) {
        unbind();
    }

    private void unbind() {
        TenantContext.Scope scope = bound.get();
        if (scope != null) {
            bound.remove();
            scope.close();
        }
    }
}
