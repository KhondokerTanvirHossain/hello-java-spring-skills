package com.elioo.appointment.core.tenancy;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tenants this service knows, in memory (P51, R2): rebuilt at each start from {@code platform.tenant.v1} by a
 * {@link TenantSource}, and updated as records arrive. It must exist before any tenant transaction and holds a few
 * hundred records, so it is no table. For one tenant the record with the newest {@code updatedAt} wins; a value that
 * is null or unreadable is ignored with a WARN that holds no value (D17, P32).
 */
@Slf4j
public final class TenantDirectory {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ConcurrentHashMap<String, TenantRecord> records = new ConcurrentHashMap<>();
    private final List<Consumer<TenantRecord>> listeners = new CopyOnWriteArrayList<>();
    private volatile boolean caughtUp;

    /** The tenant's record, whatever its status; empty when none was read. */
    public Optional<TenantRecord> find(String tenantId) {
        return Optional.ofNullable(tenantId == null ? null : records.get(tenantId));
    }

    /** Every record held, whatever its status. */
    public Collection<TenantRecord> all() {
        return List.copyOf(records.values());
    }

    /**
     * Takes one record of the topic. A null value is ignored with one WARN (the registry never tombstones, R17); a
     * value that is no valid record is ignored with one WARN naming its field; a record older than the one held is
     * ignored. Every record taken is passed to the listeners, in the caller's thread.
     */
    public void apply(String key, String value) {
        if (value == null) {
            log.warn("Tenant record without a value ignored: key={}", key);
            return;
        }
        TenantRecord record;
        try {
            record = TenantRecord.read(JSON, value);
        } catch (InvalidTenantRecordException e) {
            log.warn("Tenant record ignored: key={}, invalidField={}", key, e.field());
            return;
        }
        TenantRecord kept = records.merge(record.id(), record,
                (held, incoming) -> incoming.updatedAt().isBefore(held.updatedAt()) ? held : incoming);
        if (kept == record) {
            notifyListeners(record);
        }
    }

    /** The source has read the topic to the end once. It stays true. */
    public void markCaughtUp() {
        caughtUp = true;
    }

    public boolean caughtUp() {
        return caughtUp;
    }

    /** Registers a listener for every record taken; a listener that throws is logged by class and skipped. */
    public void onChange(Consumer<TenantRecord> listener) {
        listeners.add(listener);
    }

    private void notifyListeners(TenantRecord record) {
        for (Consumer<TenantRecord> listener : listeners) {
            try {
                listener.accept(record);
            } catch (RuntimeException e) {
                log.warn("Tenant listener failed: error={}", e.getClass().getSimpleName());
            }
        }
    }
}
