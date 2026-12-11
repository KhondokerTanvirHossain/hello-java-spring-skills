package com.elioo.audit.store;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.audit.core.util.Ids;
import com.elioo.audit.ingest.ActivityRecord;

/**
 * Stores the gateway's activity records (GUIDE §17): one JDBC batch in one transaction, so a failed
 * batch leaves no half of it behind and a retry of the whole batch adds no more than the duplicates
 * the table tolerates. No dedupe and no hash chain: the table is the usage trail, not the audit trail.
 *
 * <p>Not final: {@code @Transactional} proxies the class.
 */
public class ActivityStore {

    private static final String INSERT = """
            INSERT INTO audit.activity_record (id, occurred_at, received_at, user_id, method, route, status,
                duration_ms, trace_id, client_ip, app_version, platform, gateway_instance, tenant_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS inet), ?, ?, ?, ?)""";

    private final JdbcTemplate db;
    private final JdbcClient client;
    private final Clock clock;

    public ActivityStore(JdbcTemplate db, Clock clock) {
        this.db = Objects.requireNonNull(db, "db");
        this.client = JdbcClient.create(db);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Inserts every record as a new row: its id made here (UUIDv7), {@code received_at} the clock's time.
     * Nothing is stored when one insert fails.
     */
    @Transactional
    public void insertAll(List<ActivityRecord> records) {
        insertAll(records, Collections.nCopies(records.size(), null));
    }

    /**
     * As {@link #insertAll(List)}, each record with its tenant: {@code tenants.get(i)} is the slug of
     * {@code records.get(i)}, or null for a record of no tenant. Each tenant of the batch takes its lock first, in slug
     * order ({@link TenantLock}); a record of a tenant removed whole is not stored. Records of no tenant take no lock.
     *
     * @return how many records were not stored because their tenant was removed
     */
    @Transactional
    public int insertAll(List<ActivityRecord> records, List<String> tenants) {
        if (records.size() != tenants.size()) {
            throw new IllegalArgumentException("one tenant (or null) per record");
        }
        if (records.isEmpty()) {
            return 0;
        }
        Map<String, Boolean> removed = new TreeMap<>();
        tenants.stream().filter(Objects::nonNull).forEach(tenant -> removed.put(tenant, false));
        removed.replaceAll((tenant, unused) -> TenantLock.lockAndCheckRemoved(client, tenant));
        if (removed.containsValue(true)) {
            List<ActivityRecord> keptRecords = new ArrayList<>(records.size());
            List<String> keptTenants = new ArrayList<>(records.size());
            for (int i = 0; i < records.size(); i++) {
                if (tenants.get(i) == null || !removed.get(tenants.get(i))) {
                    keptRecords.add(records.get(i));
                    keptTenants.add(tenants.get(i));
                }
            }
            insertBatch(keptRecords, keptTenants);
            return records.size() - keptRecords.size();
        }
        insertBatch(records, tenants);
        return 0;
    }

    private void insertBatch(List<ActivityRecord> records, List<String> tenants) {
        if (records.isEmpty()) {
            return;
        }
        OffsetDateTime receivedAt = utc(Instant.now(clock).truncatedTo(ChronoUnit.MICROS));
        db.batchUpdate(INSERT, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                ActivityRecord r = records.get(i);
                ps.setObject(1, Ids.newId());
                ps.setObject(2, utc(r.time()));
                ps.setObject(3, receivedAt);
                ps.setString(4, r.userId());
                ps.setString(5, r.method());
                ps.setString(6, r.route());
                ps.setInt(7, r.status());
                ps.setInt(8, r.durationMs());
                ps.setString(9, r.traceId());
                ps.setString(10, r.clientIp());
                ps.setString(11, r.appVersion());
                ps.setString(12, r.platform());
                ps.setString(13, r.gatewayInstance());
                ps.setString(14, tenants.get(i));
            }

            @Override
            public int getBatchSize() {
                return records.size();
            }
        });
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
