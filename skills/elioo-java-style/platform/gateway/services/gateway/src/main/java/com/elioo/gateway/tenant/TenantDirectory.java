package com.elioo.gateway.tenant;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The gateway's own copy of the tenants. One immutable snapshot (the records and four indexes) sits behind an
 * {@link AtomicReference} and is replaced whole on every {@link #apply}, so readers never lock.
 *
 * <p>An identity (realm, organization id, client id or host) claimed by two records is in no index: every
 * lookup through it is empty, and it resolves again once one of the two changes or goes. A {@code removed}
 * record is found by slug only.
 */
public final class TenantDirectory {

    private static final Logger LOG = LoggerFactory.getLogger(TenantDirectory.class);
    private static final String REALM = "realm";
    private static final String ORGANIZATION = "organization";
    private static final String CLIENT = "client";
    private static final String HOST = "host";
    /** Separates the parts of a conflict key: kind, identity value (never logged), slugs. */
    private static final String SEP = "\u0000";

    private final MeterRegistry meters;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(Snapshot.EMPTY);
    private volatile boolean caughtUp;

    public TenantDirectory(MeterRegistry meters) {
        this.meters = meters;
    }

    /** Applies one registry message; a null value is a tombstone and the tenant is forgotten. */
    public synchronized void apply(String key, byte[] value) {
        if (key == null) {
            meters.counter("gateway.tenant.records.invalid").increment();
            return;
        }
        Snapshot current = snapshot.get();
        Map<String, TenantRecord> records = new HashMap<>(current.records());
        if (value == null) {
            records.remove(key);
        } else {
            Optional<TenantRecord> read = TenantRecordReader.read(key, value);
            if (read.isEmpty()) {
                meters.counter("gateway.tenant.records.invalid").increment();
                return;
            }
            records.put(key, read.get());
        }
        Snapshot next = Snapshot.of(records);
        for (String conflict : next.conflicts()) {
            if (!current.conflicts().contains(conflict)) {
                String[] parts = conflict.split(SEP, 3);
                String kind = parts[0];
                LOG.error("tenant identity claimed twice: {} claimed by {}", kind, parts[2]);
                meters.counter("gateway.tenant.conflicts", "kind", kind).increment();
            }
        }
        snapshot.set(next);
    }

    /** The registry topic has been read to the end once. */
    public void markCaughtUp() {
        caughtUp = true;
    }

    public boolean caughtUp() {
        return caughtUp;
    }

    /** The record under this slug, whatever its status (a removed tenant is told from an unknown one). */
    public Optional<TenantRecord> bySlug(String slug) {
        return lookup(snapshot.get().records(), slug);
    }

    public Optional<TenantRecord> byRealm(String realm) {
        return lookup(snapshot.get().realms(), realm);
    }

    public Optional<TenantRecord> byOrganization(String organizationId) {
        return lookup(snapshot.get().organizations(), organizationId);
    }

    public Optional<TenantRecord> byClient(String clientId) {
        return lookup(snapshot.get().clients(), clientId);
    }

    /** By host name only, without regard to case; never a port. */
    public Optional<TenantRecord> byHost(String hostName) {
        return hostName == null ? Optional.empty()
                : lookup(snapshot.get().hosts(), hostName.toLowerCase(Locale.ROOT));
    }

    /** True for a realm some tenant owns, whatever its status but {@code removed}. */
    public boolean knownRealm(String realm) {
        return byRealm(realm).isPresent();
    }

    /**
     * True for an organization id that a removed tenant names and no other tenant holds: Keycloak no longer has it, so
     * its members' tokens are refused before any introspection call (RealmTokenCheck).
     */
    public boolean removedOrganization(String organizationId) {
        return organizationId != null && byOrganization(organizationId).isEmpty()
                && snapshot.get().records().values().stream().anyMatch(record -> record.status() == TenantStatus.REMOVED
                        && organizationId.equals(record.identity().organizationId()));
    }

    public int size() {
        return snapshot.get().records().size();
    }

    private static Optional<TenantRecord> lookup(Map<String, TenantRecord> index, String key) {
        return key == null ? Optional.empty() : Optional.ofNullable(index.get(key));
    }

    private record Snapshot(Map<String, TenantRecord> records, Map<String, TenantRecord> realms,
            Map<String, TenantRecord> organizations, Map<String, TenantRecord> clients,
            Map<String, TenantRecord> hosts, Set<String> conflicts) {

        static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of());

        static Snapshot of(Map<String, TenantRecord> records) {
            Map<String, Set<String>> realms = new HashMap<>();
            Map<String, Set<String>> organizations = new HashMap<>();
            Map<String, Set<String>> clients = new HashMap<>();
            Map<String, Set<String>> hosts = new HashMap<>();
            for (TenantRecord record : records.values()) {
                if (record.status() == TenantStatus.REMOVED) {
                    continue;
                }
                claim(realms, record.identity().realm(), record.id());
                claim(organizations, record.identity().organizationId(), record.id());
                record.identity().clientIds().forEach(id -> claim(clients, id, record.id()));
                record.hosts().forEach(host -> claim(hosts, host.toLowerCase(Locale.ROOT), record.id()));
            }
            Set<String> conflicts = new HashSet<>();
            return new Snapshot(Map.copyOf(records),
                    index(records, realms, REALM, conflicts), index(records, organizations, ORGANIZATION, conflicts),
                    index(records, clients, CLIENT, conflicts), index(records, hosts, HOST, conflicts),
                    Set.copyOf(conflicts));
        }

        private static void claim(Map<String, Set<String>> claims, String identity, String slug) {
            if (identity != null) {
                claims.computeIfAbsent(identity, k -> new TreeSet<>()).add(slug);
            }
        }

        /** The conflict key holds the identity value so two conflicts stay two; only kind and slugs are ever logged. */
        private static Map<String, TenantRecord> index(Map<String, TenantRecord> records,
                Map<String, Set<String>> claims, String kind, Set<String> conflicts) {
            Map<String, TenantRecord> index = new HashMap<>();
            claims.forEach((identity, slugs) -> {
                if (slugs.size() == 1) {
                    index.put(identity, records.get(slugs.iterator().next()));
                } else {
                    List<String> sorted = new ArrayList<>(slugs);
                    conflicts.add(kind + SEP + identity + SEP + String.join(", ", sorted));
                }
            });
            return Map.copyOf(index);
        }
    }
}
