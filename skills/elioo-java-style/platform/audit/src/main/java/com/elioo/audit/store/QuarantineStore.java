package com.elioo.audit.store;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.audit.core.util.Ids;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@code audit.audit_quarantine} (GUIDE §17): where a record that cannot be read or stored for any
 * reason but a transient one is kept, instead of a dead-letter topic, as long as the audit trail.
 * The key and value are stored byte for byte. The headers as JSON, name to text (a repeated name keeps
 * its last): a value's UTF-8 text, with U+FFFD for bytes that are not UTF-8 and for NUL, which jsonb
 * refuses; a header that broke the insert would leave its record retried forever. The failure's class
 * name only, never its message, which can quote the data; the time from the {@link Clock}.
 *
 * <p>A tenant's record first takes the tenant's lock ({@link TenantLock}) and is not stored when the tenant was removed
 * whole: its row would hold the removed tenant's value again, for as long as the audit trail. A record that fails while
 * its tenant is removed is either stored before the removal (and removed with the rest) or not stored at all. A record
 * of no tenant takes no lock, as before.
 *
 * <p>Not final: {@code @Transactional} proxies the class.
 */
public class QuarantineStore {

    private static final char NUL = '\u0000';
    private static final char REPLACEMENT = '�';

    private final JdbcClient db;
    private final JsonMapper mapper;
    private final Clock clock;

    public QuarantineStore(JdbcClient db, JsonMapper mapper, Clock clock) {
        this.db = Objects.requireNonNull(db, "db");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Stores the record and the class of the failure that put it aside.
     *
     * @throws org.springframework.dao.DataAccessException the row is not stored; the listener tries the
     *                                                     record again
     */
    public void quarantine(QuarantinedRecord record, Class<? extends Throwable> error) {
        quarantine(record, error, null);
    }

    /**
     * As {@link #quarantine(QuarantinedRecord, Class)}, with the tenant of a record whose {@code tenant-id}
     * header is a valid slug; null when it has none or an invalid one.
     *
     * @return false when the tenant was removed whole: nothing is stored
     */
    @Transactional
    public boolean quarantine(QuarantinedRecord record, Class<? extends Throwable> error, String tenantId) {
        if (tenantId != null && TenantLock.lockAndCheckRemoved(db, tenantId)) {
            return false;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (QuarantinedRecord.Header header : record.headers()) {
            headers.put(jsonbSafe(header.name()),
                    header.value() == null ? null : jsonbSafe(new String(header.value(), StandardCharsets.UTF_8)));
        }
        db.sql("""
                INSERT INTO audit.audit_quarantine (id, topic, partition, record_offset, record_key, record_value,
                    headers, error_class, quarantined_at, tenant_id)
                VALUES (:id, :topic, :partition, :offset, :key, :value, :headers::jsonb, :errorClass, :at, :tenantId)
                """)
                .param("id", Ids.newId())
                .param("topic", record.topic())
                .param("partition", record.partition())
                .param("offset", record.offset())
                .param("key", record.key())
                .param("value", record.value())
                .param("headers", mapper.writeValueAsString(headers))
                .param("errorClass", error.getName())
                .param("at", OffsetDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC))
                .param("tenantId", tenantId, java.sql.Types.VARCHAR)
                .update();
        return true;
    }

    /** How many records are in quarantine: the {@code audit.quarantine.records} gauge. */
    public long count() {
        return db.sql("SELECT count(*) FROM audit.audit_quarantine").query(Long.class).single();
    }

    /**
     * The newest {@code n} records' sources and failure classes, newest first: never a key, value or header,
     * which can hold the personal data the audit trail carries.
     */
    public List<QuarantineEntry> latest(int n) {
        return db.sql("""
                SELECT topic, partition, record_offset, error_class, quarantined_at FROM audit.audit_quarantine
                ORDER BY quarantined_at DESC, id DESC LIMIT :n""")
                .param("n", n)
                .query((rs, rowNum) -> new QuarantineEntry(rs.getString("topic"), rs.getInt("partition"),
                        rs.getLong("record_offset"), rs.getString("error_class"),
                        rs.getObject("quarantined_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private static String jsonbSafe(String text) {
        return text.replace(NUL, REPLACEMENT);
    }
}
