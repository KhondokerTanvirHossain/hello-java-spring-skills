package com.elioo.appointment.core.tenancy;

import java.nio.charset.StandardCharsets;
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
 * same way: it will never be served again, so retrying it in place would stall the partition for every tenant. Any other
 * slug is only checked for its form: a tenant the directory does not hold yet fails in the use case's transaction with
 * {@code TENANT_NOT_READY}, which the error handler retries in place until the directory has it. Registered on every
 * listener container factory by {@code TenancyConfig}, before any interceptor of the service's own.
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
        if (directory.get().find(tenant).filter(known -> known.status() == TenantStatus.REMOVED).isPresent()) {
            throw new RemovedTenantException();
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
