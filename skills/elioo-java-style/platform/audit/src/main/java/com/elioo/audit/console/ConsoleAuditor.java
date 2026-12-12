package com.elioo.audit.console;

import java.time.Clock;
import java.time.Instant;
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
 * downloads are written to the {@code console} stream, as rows of the audit trail, before the result goes to
 * the auditor. The run modes record themselves here too; the retention run after its work, with what it removed. A write that fails fails the action: the caller gets no data with no row behind it.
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
    static final String SERVICE = "audit";
    static final String ACTOR_TYPE = "AUDITOR";
    /** Tries on a forked stream: two writers on the console stream at once is rare, three in a row is not expected. */
    static final int TRIES = 3;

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
     * Writes one row.
     *
     * @param action    what happened
     * @param actor     who: the auditor's subject, or the run mode's name
     * @param roles     the actor's roles
     * @param subjectId the data subject searched for, when there is one
     * @param query     the request's parameters, kept as the row's {@code query.after}; null is none
     * @throws StreamForkedException the stream's head moved on every one of three tries
     * @throws IllegalStateException called inside a transaction, which would keep a failed try's transaction open
     */
    public void record(Action action, String actor, List<String> roles, UUID subjectId, Map<String, String> query) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ConsoleAuditor.record runs outside a transaction: each try is its own");
        }
        IncomingAuditEvent event = new IncomingAuditEvent(Ids.newId(), SERVICE, serviceVersion, STREAM, null,
                subjectId, action.name(), actor, ACTOR_TYPE, roles, Instant.now(clock),
                MDC.get(MDCKeys.REQUEST_TRACE_ID), MDC.get(MDCKeys.CLIENT_REQUEST_ID), changesOf(query), null);
        for (int attempt = 1; ; attempt++) {
            try {
                store.append(STREAM, event);
                return;
            } catch (StreamForkedException forked) {
                if (attempt == TRIES) {
                    log.error("Console audit write lost the stream head {} times, action {}", TRIES, action);
                    throw forked;
                }
                log.warn("Console audit write lost the stream head, try {} of {}, action {}", attempt, TRIES, action);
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
