package com.elioo.audit.store;

import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.audit.chain.ChainHash;
import com.elioo.audit.chain.ChainRow;
import com.elioo.audit.ingest.IncomingAuditEvent;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appends one audit event to its stream's hash chain (GUIDE §17), in one transaction: the dedupe row,
 * the {@code audit_event} row chained to the stream's head, and the head moved forward. The head moves
 * only from the hash this writer read ({@code where last_hash = ?}): a second writer on the stream (a
 * consumer that lost its partition) matches no row, gets {@link StreamForkedException}, and its whole
 * transaction rolls back, so the chain never forks.
 *
 * <p>Not final: {@code @Transactional} proxies the class.
 */
public class AuditEventStore {

    /** What an append did: stored, already stored, or nothing because its tenant was removed whole. */
    public enum Outcome { STORED, DUPLICATE, TENANT_REMOVED }

    private final JdbcClient db;
    private final JsonMapper mapper;
    private final Clock clock;

    public AuditEventStore(JdbcClient db, JsonMapper mapper, Clock clock) {
        this.db = Objects.requireNonNull(db, "db");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Stores {@code event} as the next row of {@code stream}, or nothing when its audit id is already stored.
     *
     * @param stream {@code <topic>:<partition>}, or {@code console}
     * @throws StreamForkedException when the head moved since it was read; nothing is written
     */
    @Transactional
    public Outcome append(String stream, IncomingAuditEvent event) {
        return append(stream, null, event);
    }

    /**
     * Stores {@code event} as the next row of a tenant's {@code stream}, or nothing when its audit id is already
     * stored. A tenant's event first takes the tenant's lock ({@link TenantLock}) and is not stored when the tenant was
     * removed whole ({@link Outcome#TENANT_REMOVED}, nothing written, not even the dedupe row). An event of no tenant takes
     * no lock and reads no marker, as before.
     *
     * @param stream   {@code <tenantId>/<topic>:<partition>} for a tenant's event, else as {@link #append(String, IncomingAuditEvent)}
     * @param tenantId the tenant's slug, which the stream must start with; null is no tenant
     * @throws StreamForkedException when the head moved since it was read; nothing is written
     */
    @Transactional
    public Outcome append(String stream, String tenantId, IncomingAuditEvent event) {
        return store(stream, tenantId, event);
    }

    /**
     * As {@link #append(String, String, IncomingAuditEvent)}, with every lock wait of the transaction cut at
     * {@code lockWait} ({@code SET LOCAL lock_timeout}): the tenant's lock, which a removal holds through its whole
     * delete, and the stream's head. For a caller that must answer a person in time (the console); the ingest waits.
     *
     * @param lockWait at least a millisecond
     * @throws org.springframework.dao.DataAccessException a lock was not had within {@code lockWait} (Postgres's
     *                                                     {@code lock_timeout}); nothing is written
     */
    @Transactional
    public Outcome append(String stream, String tenantId, IncomingAuditEvent event, Duration lockWait) {
        if (lockWait.toMillis() < 1) {
            throw new IllegalArgumentException("a lock wait is at least a millisecond");
        }
        db.sql("SET LOCAL lock_timeout = '" + lockWait.toMillis() + "ms'").update();
        return store(stream, tenantId, event);
    }

    private Outcome store(String stream, String tenantId, IncomingAuditEvent event) {
        if (tenantId != null && !stream.startsWith(tenantId + "/")) {
            throw new IllegalArgumentException("a tenant's stream starts with its slug");
        }
        if (tenantId != null && TenantLock.lockAndCheckRemoved(db, tenantId)) {
            return Outcome.TENANT_REMOVED;
        }
        // timestamptz keeps microseconds: a time is truncated before it is hashed and stored, or the
        // row read back would hash differently (Postgres rounds the nanoseconds away).
        Instant receivedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        int fresh = db.sql("INSERT INTO audit.audit_dedupe (audit_id, received_at) VALUES (:auditId, :receivedAt)"
                        + " ON CONFLICT DO NOTHING")
                .param("auditId", event.auditId())
                .param("receivedAt", utc(receivedAt))
                .update();
        if (fresh == 0) {
            return Outcome.DUPLICATE;
        }
        db.sql("INSERT INTO audit.stream_head (stream, last_seq, last_hash) VALUES (:stream, 0, :genesis)"
                        + " ON CONFLICT DO NOTHING")
                .param("stream", stream)
                .param("genesis", ChainHash.GENESIS)
                .update();
        Head head = db.sql("SELECT last_seq, last_hash FROM audit.stream_head WHERE stream = :stream")
                .param("stream", stream)
                .query((rs, rowNum) -> new Head(rs.getLong("last_seq"), rs.getString("last_hash")))
                .single();

        ChainRow row = rowOf(stream, head.lastSeq() + 1, event, receivedAt);
        String hash = ChainHash.next(head.lastHash(), row);
        insert(row, tenantId, head.lastHash(), hash);

        int moved = db.sql("UPDATE audit.stream_head SET last_seq = :seq, last_hash = :hash"
                        + " WHERE stream = :stream AND last_hash = :expected")
                .param("seq", row.seq())
                .param("hash", hash)
                .param("stream", stream)
                .param("expected", head.lastHash())
                .update();
        if (moved == 0) {
            throw new StreamForkedException(stream);
        }
        return Outcome.STORED;
    }

    /**
     * The row as it will be stored: times to microseconds; no roles and no changes as the columns'
     * empty defaults (both are NOT NULL), so the hash covers what the row reads back as.
     */
    private ChainRow rowOf(String stream, long seq, IncomingAuditEvent event, Instant receivedAt) {
        List<String> roles = event.actorRoles() == null ? List.of() : event.actorRoles();
        JsonNode changes = event.changes() == null || event.changes().isNull()
                ? mapper.createObjectNode() : event.changes();
        return new ChainRow(stream, seq, event.auditId(), event.service(), event.serviceVersion(), event.entityType(),
                event.entityId(), event.subjectId(), event.action(), event.actor(), event.actorType(), roles,
                event.occurredAt().truncatedTo(ChronoUnit.MICROS), receivedAt, event.traceId(),
                event.clientRequestId(), changes, event.purpose());
    }

    private void insert(ChainRow row, String tenantId, String prevHash, String hash) {
        db.sql("""
                INSERT INTO audit.audit_event (stream, seq, audit_id, service, service_version, entity_type, entity_id,
                    subject_id, action, actor, actor_type, actor_roles, occurred_at, received_at, trace_id,
                    client_request_id, changes, purpose, prev_hash, hash, tenant_id)
                VALUES (:stream, :seq, :auditId, :service, :serviceVersion, :entityType, :entityId, :subjectId,
                    :action, :actor, :actorType, :actorRoles, :occurredAt, :receivedAt, :traceId, :clientRequestId,
                    CAST(:changes AS jsonb), :purpose, :prevHash, :hash, :tenantId)
                """)
                .param("stream", row.stream())
                .param("seq", row.seq())
                .param("auditId", row.auditId())
                .param("service", row.service())
                .param("serviceVersion", row.serviceVersion())
                .param("entityType", row.entityType())
                .param("entityId", row.entityId())
                .param("subjectId", row.subjectId())
                .param("action", row.action())
                .param("actor", row.actor())
                .param("actorType", row.actorType())
                .param("actorRoles", row.actorRoles().toArray(String[]::new))
                .param("occurredAt", utc(row.occurredAt()))
                .param("receivedAt", utc(row.receivedAt()))
                .param("traceId", row.traceId())
                .param("clientRequestId", row.clientRequestId())
                .param("changes", mapper.writeValueAsString(row.changes()), Types.VARCHAR)
                .param("purpose", row.purpose())
                .param("prevHash", prevHash)
                .param("hash", hash)
                .param("tenantId", tenantId, Types.VARCHAR)
                .update();
    }

    private static OffsetDateTime utc(Instant time) {
        return OffsetDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    private record Head(long lastSeq, String lastHash) {
    }
}
