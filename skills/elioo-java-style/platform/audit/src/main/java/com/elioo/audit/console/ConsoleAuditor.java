package com.elioo.audit.console;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.elioo.audit.core.filters.MDCKeys;
import com.elioo.audit.core.util.Ids;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.StreamForkedException;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The console audits itself (GUIDE §17): sign-in, refused sign-in, search, export, verify and the digest
 * downloads are written to the {@code console} stream (or a tenant's own, below), as rows of the audit trail,
 * before the result goes to the auditor. The run modes record themselves here too; the retention run after its work, with what it removed. A write that fails fails the action: the caller gets no data with no row behind it.
 *
 * <p>An action about one tenant (R8) goes to that tenant's own stream, {@code <slug>/console}, with {@code tenant_id}
 * set, so it is read in that tenant's scope only and leaves with the tenant's other streams when the tenant is removed:
 * a tenant user's sign-in, search, export, verify and refusals, and the platform-auditor's read of one tenant. The
 * platform's own actions stay in {@code console}: the platform-auditor's sign-in and every-stream verify, an auditor's
 * with no tenant, the digests, the run modes, the registry's export and {@code TENANT_STREAMS_REMOVED}. An action about
 * a tenant that was removed is not done: one refusal row goes to {@code console} in its place, naming the tenant, the
 * action and the reason only, and {@link RemovedTenantException} is thrown.
 *
 * <p>A write waits at most {@link #LOCK_WAIT} for a lock: a tenant's removal holds the tenant's lock through its whole
 * delete, and a console request about that tenant answers 503 (try again) in seconds instead of holding a pool
 * connection, which the ingest shares, until the removal ends. The ingest's appends wait as before.
 *
 * <p>Not transactional on purpose. Each try is {@link AuditEventStore#append}'s own transaction, called
 * through its proxy: a forked stream rolls that transaction back, and the next try starts a new one that reads
 * the new head. A transaction around the loop would keep the failed one open. A bean in every run mode: the
 * run modes use it with the console off and no web context.
 *
 * <p>A row carries ids and the query's parameters, which the trail keeps; the log carries ids and action
 * names only, never a parameter value.
 */
@Slf4j
public class ConsoleAuditor {

    /**
     * What the console records. {@code TENANT_STREAMS_REMOVED} is written by {@code audit.remove_tenant_streams} itself,
     * in the removal's transaction, never through this class: the name is here so every console action is in one list.
     */
    public enum Action { SIGN_IN, SIGN_IN_REFUSED, SEARCH, EXPORT, VERIFY, DIGEST_DOWNLOAD, DIGEST_WRITE,
        TENANT_STREAMS_REMOVED, RETENTION, ACCESS_REFUSED }

    static final String STREAM = "console";
    /** The reason of the refusal row an action about a removed tenant leaves in {@code console}. */
    static final String REMOVED_TENANT = "a removed tenant";
    static final String SERVICE = "audit";
    static final String ACTOR_TYPE = "AUDITOR";
    /** Tries on a forked stream: two writers on the console stream at once is rare, three in a row is not expected. */
    static final int TRIES = 3;
    /**
     * The longest a write waits for a lock. An ingest append holds a tenant's lock for milliseconds, so this never cuts
     * a normal wait; a removal holds it for minutes, and a person at a browser gets the unavailable page in 5 seconds,
     * as on any other database failure. Shorter than retention's 10 s, which waits on a table's readers.
     */
    static final Duration LOCK_WAIT = Duration.ofSeconds(5);

    private final AuditEventStore store;
    private final JsonMapper mapper;
    private final Clock clock;
    private final String serviceVersion;

    public ConsoleAuditor(AuditEventStore store, JsonMapper mapper, Clock clock, String serviceVersion) {
        this.store = Objects.requireNonNull(store, "store");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.serviceVersion = Objects.requireNonNull(serviceVersion, "serviceVersion");
    }

    /**
     * Writes one row of the platform's own to the {@code console} stream: {@link #record(Action, String, String, List,
     * UUID, Map)} with no tenant.
     *
     * @throws StreamForkedException the stream's head moved on every one of three tries
     * @throws IllegalStateException called inside a transaction, which would keep a failed try's transaction open
     */
    public void record(Action action, String actor, List<String> roles, UUID subjectId, Map<String, String> query) {
        record(action, null, actor, roles, subjectId, query);
    }

    /**
     * Writes one row: to {@code <tenant>/console} with {@code tenant_id = tenant}, or to {@code console} with no tenant.
     *
     * @param action    what happened
     * @param tenant    the tenant the action is about, a slug; null for the platform's own {@code console}
     * @param actor     who: the auditor's subject, or the run mode's name
     * @param roles     the actor's roles
     * @param subjectId the data subject searched for, when there is one
     * @param query     the request's parameters, kept as the row's {@code query.after}; null is none
     * @throws RemovedTenantException {@code tenant} was removed: nothing was written for the action, and its refusal is a
     *                                row of {@code console}
     * @throws StreamForkedException  the stream's head moved on every one of three tries
     * @throws IllegalStateException  called inside a transaction, which would keep a failed try's transaction open
     */
    public void record(Action action, String tenant, String actor, List<String> roles, UUID subjectId,
            Map<String, String> query) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ConsoleAuditor.record runs outside a transaction: each try is its own");
        }
        if (append(tenant, event(action, actor, roles, subjectId, query)) != AuditEventStore.Outcome.TENANT_REMOVED) {
            return;
        }
        // Nothing about a removed tenant is written or read: the refusal names the tenant, the action and the reason,
        // never the query's values, which were about the tenant's data.
        Map<String, String> refusal = new LinkedHashMap<>();
        refusal.put("tenant", tenant);
        refusal.put("action", action.name());
        refusal.put("reason", REMOVED_TENANT);
        Action refused = action == Action.SIGN_IN || action == Action.SIGN_IN_REFUSED
                ? Action.SIGN_IN_REFUSED : Action.ACCESS_REFUSED;
        append(null, event(refused, actor, roles, null, refusal));
        log.warn("Console action {} refused: its tenant was removed", action);
        throw new RemovedTenantException();
    }

    private IncomingAuditEvent event(Action action, String actor, List<String> roles, UUID subjectId,
            Map<String, String> query) {
        return new IncomingAuditEvent(Ids.newId(), SERVICE, serviceVersion, STREAM, null,
                subjectId, action.name(), actor, ACTOR_TYPE, roles, Instant.now(clock),
                MDC.get(MDCKeys.REQUEST_TRACE_ID), MDC.get(MDCKeys.CLIENT_REQUEST_ID), changesOf(query), null);
    }

    /** One event, up to {@link #TRIES} tries on a forked stream, each its own transaction. */
    private AuditEventStore.Outcome append(String tenant, IncomingAuditEvent event) {
        for (int attempt = 1; ; attempt++) {
            try {
                return tenant == null ? store.append(STREAM, null, event, LOCK_WAIT)
                        : store.append(tenant + "/" + STREAM, tenant, event, LOCK_WAIT);
            } catch (StreamForkedException forked) {
                if (attempt == TRIES) {
                    log.error("Console audit write lost the stream head {} times, action {}", TRIES, event.action());
                    throw forked;
                }
                log.warn("Console audit write lost the stream head, try {} of {}, action {}", attempt, TRIES,
                        event.action());
            }
        }
    }

    /** {@code {"query": {"before": null, "after": {…params…}}}} */
    private JsonNode changesOf(Map<String, String> query) {
        ObjectNode after = mapper.createObjectNode();
        if (query != null) {
            query.forEach(after::put);
        }
        ObjectNode change = mapper.createObjectNode();
        change.putNull("before");
        change.set("after", after);
        ObjectNode changes = mapper.createObjectNode();
        changes.set("query", change);
        return changes;
    }
}
