package com.elioo.appointment.core.idempotency;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;

import com.elioo.appointment.core.config.DatabaseAliases;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import io.r2dbc.spi.R2dbcException;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The kit's {@link IdempotencyPort} on the table {@code elioo.idempotency.table} names (P44): the
 * service's {@code appointment.idempotency_key}, or {@code platform.idempotency_key} with tenancy (P51),
 * whose key holds the tenant, filled from the transaction's {@code app.tenant}, and whose row-level
 * security shows a tenant transaction its own tenant's keys only (R9): no statement here names a
 * tenant, and a key never replays across tenants; through R2DBC's {@link DatabaseClient}. Only {@code core.idempotency} uses this class; a use case holds the port.
 * Nothing here blocks: every statement joins the use case's reactive transaction.
 *
 * <ul>
 *   <li>{@link #claim}: in the use case's transaction, inserts the key; the row lock it takes is held
 *       until that transaction ends. A second request with the same key waits on that lock, at most
 *       {@value #LOCK_TIMEOUT}: when the first commits, it replays the first's result; when the first
 *       rolls back, its own insert wins and it runs. Past the wait it is
 *       {@code IDEMPOTENCY_IN_PROGRESS}. A key the purge deletes between the insert and its read is
 *       free: the insert is tried again, at most {@value #CLAIM_ATTEMPTS} times. A client that
 *       disconnects cancels the chain, and the cancelled transaction rolls back: the key is free
 *       again.</li>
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

    private final DatabaseClient databaseClient;
    private final IdempotencyProperties properties;
    private final ObjectProvider<DatabaseAliases> databases;
    private final String insert;
    private final String update;
    private final String purge;
    private final String select;

    public IdempotencyStore(DatabaseClient databaseClient, IdempotencyProperties properties,
            ObjectProvider<DatabaseAliases> databases) {
        this.databaseClient = Objects.requireNonNull(databaseClient, "databaseClient");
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
    public Mono<Claim> claim(IdempotencyKey key) {
        // A transaction context is not a transaction (PROPAGATION_SUPPORTS, NOT_SUPPORTED): ask for an actual one.
        return TransactionSynchronizationManager.forCurrentTransaction()
                .onErrorMap(NoTransactionException.class, e -> noTransaction())
                .filter(TransactionSynchronizationManager::isActualTransactionActive)
                .switchIfEmpty(Mono.error(IdempotencyStore::noTransaction))
                .flatMap(transaction -> claimOrReplay(transaction, key, 1));
    }

    /**
     * The insert that met a row takes no lock on it: the purge may delete an expired one before the
     * select reads it. The key is then free, and the insert is tried again.
     */
    private Mono<Claim> claimOrReplay(TransactionSynchronizationManager transaction, IdempotencyKey key, int attempt) {
        return insert(key).flatMap(inserted -> inserted ? claimed(transaction, key) : stored(key)
                .switchIfEmpty(Mono.defer(() -> {
                    if (attempt == CLAIM_ATTEMPTS) {
                        return Mono.<Claim>error(new IllegalStateException(
                                "IdempotencyPort.claim met a key deleted before it could be read, " + CLAIM_ATTEMPTS + " times"));
                    }
                    log.debug("Idempotency-Key purged between its insert and its read: claiming it again");
                    return claimOrReplay(transaction, key, attempt + 1);
                })));
    }

    @Override
    public Mono<Void> complete(IdempotencyKey key, String resultType, UUID resultId, int statusCode) {
        try {
            requireResult(resultType, resultId, statusCode);
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }
        return TransactionSynchronizationManager.forCurrentTransaction()
                .onErrorResume(NoTransactionException.class, e -> Mono.empty())
                .mapNotNull(transaction -> (ClaimedKeys) transaction.getResource(CLAIMED_KEYS))
                .filter(keys -> keys.holds(key))
                .switchIfEmpty(Mono.error(IdempotencyStore::notClaimed))
                .flatMap(keys -> databaseClient.sql(update)
                        .bind("resultType", resultType)
                        .bind("resultId", resultId)
                        .bind("statusCode", statusCode)
                        .bind("scope", key.scope())
                        .bind("key", key.key())
                        .fetch()
                        .rowsUpdated()
                        .flatMap(updated -> updated == 1
                                ? Mono.<Void>fromRunnable(() -> keys.completed(key))
                                : Mono.<Void>error(notClaimed())));
    }

    /**
     * Deletes the keys older than {@code elioo.idempotency.ttl}, {@value #PURGE_BATCH} at a time,
     * until a batch deletes fewer; rows a running request holds are skipped, never waited for. With
     * several databases ({@link DatabaseAliases}: tenants in schemas of their own, P51) it runs on
     * each in turn, with no tenant, as the app login; a database that fails does not keep the others
     * from being purged, and its failure is signalled once all have run.
     *
     * @return how many keys were deleted
     */
    public Mono<Integer> purgeExpired() {
        return Mono.defer(() -> {
            DatabaseAliases each = databases.getIfAvailable();
            if (each == null) {
                return purgeBatches();
            }
            return Flux.fromIterable(each.aliases())
                    .concatMapDelayError(alias -> each.runOn(alias, purgeBatches()))
                    .reduce(0, Integer::sum);
        });
    }

    /** The purge on one database. */
    private Mono<Integer> purgeBatches() {
        double ttlSeconds = properties.ttl().toMillis() / 1000.0;
        return deleteBatch(ttlSeconds)
                .expand(deleted -> deleted >= PURGE_BATCH ? deleteBatch(ttlSeconds) : Mono.empty())
                .reduce(0, Integer::sum);
    }

    private Mono<Integer> deleteBatch(double ttlSeconds) {
        return databaseClient.sql(purge)
                .bind("ttl", ttlSeconds)
                .fetch()
                .rowsUpdated()
                .map(Math::toIntExact);
    }

    /** Whether this request's insert took the key; a lock wait past {@value #LOCK_TIMEOUT} is {@code IDEMPOTENCY_IN_PROGRESS}. */
    private Mono<Boolean> insert(IdempotencyKey key) {
        return databaseClient.sql("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'").then()
                .then(Mono.defer(() -> databaseClient.sql(insert)
                        .bind("scope", key.scope())
                        .bind("key", key.key())
                        .bind("fingerprint", key.fingerprint())
                        .map(row -> row.get("scope", String.class))
                        .all()
                        .collectList()))
                .flatMap(returned -> databaseClient.sql("SET LOCAL lock_timeout TO DEFAULT").then()
                        .thenReturn(!returned.isEmpty()))
                .onErrorMap(IdempotencyStore::lockTimedOut, e -> new AppException(ErrorCode.IDEMPOTENCY_IN_PROGRESS));
    }

    private static Mono<Claim> claimed(TransactionSynchronizationManager transaction, IdempotencyKey key) {
        return Mono.fromCallable(() -> {
            ClaimedKeys.of(transaction).claimed(key);
            return new Claim.Claimed();
        });
    }

    /**
     * The row for a key whose insert met an existing one: its replay, or another request's key; empty
     * when the purge deleted it in between. A row without a result is this transaction's own claim,
     * not yet completed (another transaction's claim is waited for, and commits only with its
     * result): claiming it again is refused.
     */
    private Mono<Claim> stored(IdempotencyKey key) {
        return databaseClient.sql(select)
                .bind("scope", key.scope())
                .bind("key", key.key())
                .map(row -> new StoredKey(row.get("fingerprint", String.class), row.get("result_type", String.class),
                        row.get("result_id", UUID.class), row.get("status_code", Integer.class)))
                .one()
                .map(stored -> {
                    if (stored.resultType() == null || stored.statusCode() == null) {
                        throw new IllegalStateException("IdempotencyPort.claim met this transaction's own key, not yet"
                                + " completed: claim a key once per transaction");
                    }
                    if (!stored.fingerprint().equals(key.fingerprint())) {
                        throw new AppException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
                    }
                    log.debug("Idempotency-Key replayed: {} {}", stored.resultType(), stored.resultId());
                    return new Claim.Replay(stored.resultType(), stored.resultId(), stored.statusCode());
                });
    }

    private record StoredKey(String fingerprint, String resultType, UUID resultId, Integer statusCode) { }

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

    private static IllegalStateException noTransaction() {
        return new IllegalStateException("IdempotencyPort.claim needs the use case's transaction");
    }

    private static IllegalStateException notClaimed() {
        return new IllegalStateException("IdempotencyPort.complete needs the key claimed in this transaction:"
                + " call claim(…) first, in the same transaction");
    }

    /** Whether the driver reports {@value #LOCK_NOT_AVAILABLE} anywhere in the cause chain. */
    private static boolean lockTimedOut(Throwable e) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = e; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof R2dbcException r2dbc && LOCK_NOT_AVAILABLE.equals(r2dbc.getSqlState())) {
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

        private final TransactionSynchronizationManager transaction;
        private final Set<String> claimed = ConcurrentHashMap.newKeySet();
        private final Set<String> open = ConcurrentHashMap.newKeySet();

        private ClaimedKeys(TransactionSynchronizationManager transaction) {
            this.transaction = transaction;
        }

        /** This transaction's set, bound and registered on the first claim. */
        static ClaimedKeys of(TransactionSynchronizationManager transaction) {
            ClaimedKeys bound = (ClaimedKeys) transaction.getResource(CLAIMED_KEYS);
            if (bound == null) {
                bound = new ClaimedKeys(transaction);
                transaction.bindResource(CLAIMED_KEYS, bound);
                transaction.registerSynchronization(bound);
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
        public Mono<Void> beforeCommit(boolean readOnly) {
            if (!open.isEmpty()) {
                return Mono.error(new IllegalStateException("Idempotency-Key claimed but not completed: the use case must"
                        + " call complete(…) before its transaction commits"));
            }
            return Mono.empty();
        }

        /** A suspended transaction (an inner REQUIRES_NEW) takes its keys with it. */
        @Override
        public Mono<Void> suspend() {
            return Mono.fromRunnable(() -> transaction.unbindResource(CLAIMED_KEYS));
        }

        @Override
        public Mono<Void> resume() {
            return Mono.fromRunnable(() -> transaction.bindResource(CLAIMED_KEYS, this));
        }

        @Override
        public Mono<Void> afterCompletion(int status) {
            return Mono.fromRunnable(() -> transaction.unbindResourceIfPossible(CLAIMED_KEYS));
        }
    }
}
