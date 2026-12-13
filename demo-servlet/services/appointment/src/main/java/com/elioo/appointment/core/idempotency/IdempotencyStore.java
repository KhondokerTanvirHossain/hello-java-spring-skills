package com.elioo.appointment.core.idempotency;

import java.sql.SQLException;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.elioo.appointment.core.config.DatabaseAliases;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;

/**
 * The kit's {@link IdempotencyPort} on the table {@code elioo.idempotency.table} names (P44): the
 * service's {@code appointment.idempotency_key}, or {@code platform.idempotency_key} with tenancy (P51),
 * whose key holds the tenant, filled from the transaction's {@code app.tenant}, and whose row-level
 * security shows a tenant transaction its own tenant's keys only (R9): no statement here names a
 * tenant, and a key never replays across tenants. Only {@code core.idempotency} uses this class; a
 * use case holds the port.
 *
 * <ul>
 *   <li>{@link #claim}: in the use case's transaction, inserts the key; the row lock it takes is held
 *       until that transaction ends. A second request with the same key waits on that lock, at most
 *       {@value #LOCK_TIMEOUT}: when the first commits, it replays the first's result; when the first
 *       rolls back, its own insert wins and it runs. Past the wait it is
 *       {@code IDEMPOTENCY_IN_PROGRESS}. A key the purge deletes between the insert and its read is
 *       free: the insert is tried again, at most {@value #CLAIM_ATTEMPTS} times.</li>
 *   <li>A claimed key must be completed before its transaction commits: the commit is refused
 *       otherwise, so a key is never stored without its result. {@link #complete} takes only a key
 *       this transaction claimed, so a stored result is never overwritten, and a key is claimed once
 *       per transaction.</li>
 *   <li>{@link #purgeExpired}: deletes keys older than {@code elioo.idempotency.ttl}, in batches of
 *       {@value #PURGE_BATCH}, skipping rows a running request holds; with several databases
 *       ({@link DatabaseAliases}), on each.</li>
 * </ul>
 */
@Component
@Slf4j
public class IdempotencyStore implements IdempotencyPort {

    static final String LOCK_TIMEOUT = "5s";
    static final int PURGE_BATCH = 1000;
    /** How many times a claim inserts a key the purge deleted between its insert and its read. */
    static final int CLAIM_ATTEMPTS = 3;
    /** PostgreSQL's lock_not_available: the lock timeout ran out. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final Object CLAIMED_KEYS = new Object();

    private final JdbcClient jdbcClient;
    private final IdempotencyProperties properties;
    private final ObjectProvider<DatabaseAliases> databases;
    private final String insert;
    private final String update;
    private final String purge;
    private final String select;

    public IdempotencyStore(JdbcClient jdbcClient, IdempotencyProperties properties,
            ObjectProvider<DatabaseAliases> databases) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.databases = Objects.requireNonNull(databases, "databases");
        // The table name is validated (IdempotencyProperties: <schema>.idempotency_key), never a value. The
        // conflict names no columns: it matches the key of either table, (scope, idem_key) or
        // (tenant_id, scope, idem_key). The purge deletes the rows it locked by their ctid, so a key of
        // another tenant with the same scope and key is never touched.
        String table = properties.table();
        this.insert = """
                INSERT INTO %s (scope, idem_key, fingerprint)
                VALUES (:scope, :key, :fingerprint)
                ON CONFLICT DO NOTHING
                RETURNING scope
                """.formatted(table);
        this.update = """
                UPDATE %s
                SET result_type = :resultType, result_id = :resultId, status_code = :statusCode
                WHERE scope = :scope AND idem_key = :key
                """.formatted(table);
        this.purge = """
                DELETE FROM %1$s
                WHERE ctid IN (
                    SELECT ctid FROM %1$s
                    WHERE created_at < now() - make_interval(secs => :ttl)
                    ORDER BY created_at
                    LIMIT 1000
                    FOR UPDATE SKIP LOCKED)
                """.formatted(table);
        this.select = """
                SELECT fingerprint, result_type, result_id, status_code
                FROM %s
                WHERE scope = :scope AND idem_key = :key
                """.formatted(table);
    }

    @Override
    public Claim claim(IdempotencyKey key) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("IdempotencyPort.claim needs the use case's transaction");
        }
        // The insert that met a row takes no lock on it: the purge may delete an expired one before the
        // select reads it. The key is then free, and the insert is tried again.
        for (int attempt = 1; ; attempt++) {
            if (inserted(key)) {
                ClaimedKeys.current().claimed(key);
                return new Claim.Claimed();
            }
            Optional<Claim> stored = stored(key);
            if (stored.isPresent()) {
                return stored.get();
            }
            if (attempt == CLAIM_ATTEMPTS) {
                throw new IllegalStateException("IdempotencyPort.claim met a key deleted before it could be read, "
                        + CLAIM_ATTEMPTS + " times");
            }
            log.debug("Idempotency-Key purged between its insert and its read: claiming it again");
        }
    }

    /** Whether this request's insert took the key; a lock wait past {@value #LOCK_TIMEOUT} is {@code IDEMPOTENCY_IN_PROGRESS}. */
    private boolean inserted(IdempotencyKey key) {
        try {
            jdbcClient.sql("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'").update();
            boolean inserted = !jdbcClient.sql(insert)
                    .param("scope", key.scope())
                    .param("key", key.key())
                    .param("fingerprint", key.fingerprint())
                    .query(String.class)
                    .list()
                    .isEmpty();
            jdbcClient.sql("SET LOCAL lock_timeout TO DEFAULT").update();
            return inserted;
        } catch (DataAccessException e) {
            if (lockTimedOut(e)) {
                throw new AppException(ErrorCode.IDEMPOTENCY_IN_PROGRESS);
            }
            throw e;
        }
    }

    @Override
    public void complete(IdempotencyKey key, String resultType, UUID resultId, int statusCode) {
        requireResult(resultType, resultId, statusCode);
        ClaimedKeys bound = (ClaimedKeys) TransactionSynchronizationManager.getResource(CLAIMED_KEYS);
        if (bound == null || !bound.holds(key)) {
            throw notClaimed();
        }
        int updated = jdbcClient.sql(update)
                .param("resultType", resultType)
                .param("resultId", resultId)
                .param("statusCode", statusCode)
                .param("scope", key.scope())
                .param("key", key.key())
                .update();
        if (updated != 1) {
            throw notClaimed();
        }
        bound.completed(key);
    }

    /**
     * A replay answers what {@code complete} stores, so a result with no type, no id or a status no
     * HTTP response has is a bug in the use case: refused before anything is written.
     */
    private static void requireResult(String resultType, UUID resultId, int statusCode) {
        if (resultType == null) {
            throw new IllegalArgumentException("IdempotencyPort.complete: resultType is null");
        }
        if (resultId == null) {
            throw new IllegalArgumentException("IdempotencyPort.complete: resultId is null");
        }
        if (statusCode < 100 || statusCode > 599) {
            throw new IllegalArgumentException("IdempotencyPort.complete: statusCode is not an HTTP status (100-599)");
        }
    }

    private static IllegalStateException notClaimed() {
        return new IllegalStateException("IdempotencyPort.complete needs the key claimed in this transaction:"
                + " call claim(…) first, in the same transaction");
    }

    /**
     * Deletes the keys older than {@code elioo.idempotency.ttl}, {@value #PURGE_BATCH} at a time,
     * until a batch deletes fewer; rows a running request holds are skipped, never waited for. With
     * several databases ({@link DatabaseAliases}: tenants in schemas of their own, P51) it runs on
     * each, with no tenant, as the app login; a database that fails does not keep the others from
     * being purged, and its failure is thrown once all have run.
     *
     * @return how many keys were deleted
     */
    public int purgeExpired() {
        DatabaseAliases each = databases.getIfAvailable();
        if (each == null) {
            return purgeBatches();
        }
        int total = 0;
        RuntimeException failed = null;
        for (String alias : each.aliases()) {
            try {
                total += each.runOn(alias, this::purgeBatches);
            } catch (RuntimeException e) {
                if (failed == null) {
                    failed = e;
                } else {
                    failed.addSuppressed(e);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
        return total;
    }

    /** The purge on one database. */
    private int purgeBatches() {
        double ttlSeconds = properties.ttl().toMillis() / 1000.0;
        int total = 0;
        int deleted;
        do {
            deleted = jdbcClient.sql(purge)
                    .param("ttl", ttlSeconds)
                    .update();
            total += deleted;
        } while (deleted >= PURGE_BATCH);
        return total;
    }

    /**
     * The row for a key whose insert met an existing one: its replay, or another request's key; empty
     * when the purge deleted it in between. A row without a result is this transaction's own claim,
     * not yet completed (another transaction's claim is waited for, and commits only with its
     * result): claiming it again is refused.
     */
    private Optional<Claim> stored(IdempotencyKey key) {
        return jdbcClient.sql(select)
                .param("scope", key.scope())
                .param("key", key.key())
                .query((rs, row) -> new StoredKey(rs.getString("fingerprint"), rs.getString("result_type"),
                        rs.getObject("result_id", UUID.class), rs.getObject("status_code", Integer.class)))
                .optional()
                .map(stored -> replay(stored, key));
    }

    private static Claim replay(StoredKey stored, IdempotencyKey key) {
        if (stored.resultType() == null || stored.statusCode() == null) {
            throw new IllegalStateException("IdempotencyPort.claim met this transaction's own key, not yet completed:"
                    + " claim a key once per transaction");
        }
        if (!stored.fingerprint().equals(key.fingerprint())) {
            throw new AppException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        log.debug("Idempotency-Key replayed: {} {}", stored.resultType(), stored.resultId());
        return new Claim.Replay(stored.resultType(), stored.resultId(), stored.statusCode());
    }

    private record StoredKey(String fingerprint, String resultType, UUID resultId, Integer statusCode) { }

    /** Whether the driver reports {@value #LOCK_NOT_AVAILABLE} anywhere in the cause chain. */
    private static boolean lockTimedOut(Throwable e) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = e; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof SQLException sql && LOCK_NOT_AVAILABLE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The keys this transaction claimed, and which of them are not completed yet, bound to the
     * transaction as a resource. Its {@code beforeCommit} refuses the commit while any is open.
     */
    private static final class ClaimedKeys implements TransactionSynchronization {

        private final Set<String> claimed = new HashSet<>();
        private final Set<String> open = new HashSet<>();

        /** This transaction's set, bound and registered on the first claim. */
        static ClaimedKeys current() {
            ClaimedKeys bound = (ClaimedKeys) TransactionSynchronizationManager.getResource(CLAIMED_KEYS);
            if (bound == null) {
                bound = new ClaimedKeys();
                TransactionSynchronizationManager.bindResource(CLAIMED_KEYS, bound);
                TransactionSynchronizationManager.registerSynchronization(bound);
            }
            return bound;
        }

        void claimed(IdempotencyKey key) {
            claimed.add(id(key));
            open.add(id(key));
        }

        boolean holds(IdempotencyKey key) {
            return claimed.contains(id(key));
        }

        void completed(IdempotencyKey key) {
            open.remove(id(key));
        }

        private static String id(IdempotencyKey key) {
            return key.scope() + "\n" + key.key();
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            if (!open.isEmpty()) {
                throw new IllegalStateException("Idempotency-Key claimed but not completed: the use case must call"
                        + " complete(…) before its transaction commits");
            }
        }

        /** A suspended transaction (an inner REQUIRES_NEW) takes its keys with it. */
        @Override
        public void suspend() {
            TransactionSynchronizationManager.unbindResource(CLAIMED_KEYS);
        }

        @Override
        public void resume() {
            TransactionSynchronizationManager.bindResource(CLAIMED_KEYS, this);
        }

        @Override
        public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(CLAIMED_KEYS);
        }
    }
}
