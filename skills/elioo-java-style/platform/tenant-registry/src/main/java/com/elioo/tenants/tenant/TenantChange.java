package com.elioo.tenants.tenant;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.Processes;
import com.elioo.tenants.lifecycle.StepState;
import com.elioo.tenants.lifecycle.StepStore;

/**
 * Every change a platform admin makes to a tenant (T§5.5, T§5.6), each in one transaction: the record, its history row
 * (R13), its event on {@code platform.tenant.v1} (R1) and the steps it starts, all written or none. A change that is not
 * allowed is a 409 naming the tenant's status, with nothing written.
 *
 * <p>A tenant is not published when it is created or while it is provisioning (R2): the migrate step publishes it first.
 */
public class TenantChange {

    private static final String SUPERSEDED = "superseded by offboarding";
    private static final int REASON_MAX = 500;

    private final TenantStore store;
    private final TenantHistory history;
    private final TenantEvents events;
    private final StepStore steps;
    private final RegistryProperties settings;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final HostsChanged hostsChanged;

    public TenantChange(TenantStore store, TenantHistory history, TenantEvents events, StepStore steps,
            RegistryProperties settings, TransactionTemplate tx, Clock clock) {
        this(store, history, events, steps, settings, tx, clock, tenant -> null);
    }

    /** As above, and {@code hostsChanged} runs after a change of a realm tenant's hosts has been stored. */
    public TenantChange(TenantStore store, TenantHistory history, TenantEvents events, StepStore steps,
            RegistryProperties settings, TransactionTemplate tx, Clock clock, HostsChanged hostsChanged) {
        this.hostsChanged = hostsChanged;
        this.store = store;
        this.history = history;
        this.events = events;
        this.steps = steps;
        this.settings = settings;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * Stores a provisioning tenant, writes its history row {@code created} and lays out the provisioning steps, all
     * pending. Nothing is published (R2).
     *
     * @throws AppException {@code FIELD_INVALID} when the id is not a slug (the database check alone admits {@code a--b});
     *                      {@code CONFLICT} when the id or a host is taken
     */
    public Tenant create(Tenant tenant, String actor) {
        if (!Slug.valid(tenant.id())) {
            throw new AppException(ErrorCode.FIELD_INVALID,
                    "id: must be a slug (a-z, 0-9, single hyphens, 2 to 31 characters, starting with a letter)");
        }
        return tx.execute(status -> {
            store.insert(tenant);
            history.record(tenant.id(), actor, "created", Map.of("modes", tenant.modes().stream().map(TenantMode::json).toList()));
            steps.start(tenant.id(), Process.PROVISION, Processes.PROVISION);
            return store.get(tenant.id());
        });
    }

    /**
     * Moves the tenant along its lifecycle and publishes it. Offboarding starts the offboard process and sets the
     * time offboarding began; from provisioning it first skips the provisioning steps still open, so the offboard
     * process is the one the engine runs next.
     *
     * @param reason why, kept with a suspension (1 to 500 characters, required); dropped otherwise
     * @throws AppException {@code CONFLICT} {@code tenant <id> is <status>} when the move is not allowed, or when a
     *                      step runs while a provisioning tenant is offboarded; {@code NOT_FOUND}
     */
    public Tenant moveTo(String id, TenantStatus next, String reason, String actor) {
        return move(id, next, reason, actor, null);
    }

    /** Suspends an active tenant; the gateway refuses it within the read model's lag. */
    public Tenant suspend(String id, String reason, String actor) {
        return move(id, TenantStatus.SUSPENDED, reason, actor, null);
    }

    /**
     * Suspends the tenant when it is active, deciding under the tenant's row lock, held from the check to the move; does
     * nothing, and never throws, when the tenant is in any other status or does not exist. A caller that is in a
     * transaction of its own is never rolled back by a tenant that moved on.
     *
     * @return true when the tenant was suspended
     */
    public boolean suspendIfActive(String id, String reason, String actor) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (store.findLocked(id).filter(tenant -> tenant.status() == TenantStatus.ACTIVE).isEmpty()) {
                return false;
            }
            move(id, TenantStatus.SUSPENDED, reason, actor, null);
            return true;
        }));
    }

    /** Resumes a suspended tenant (a provisioning tenant is activated by its last step, not by an admin). */
    public Tenant resume(String id, String actor) {
        return move(id, TenantStatus.ACTIVE, null, actor, TenantStatus.SUSPENDED);
    }

    /** Offboards a provisioning (no step running), active or suspended tenant. */
    public Tenant offboard(String id, String actor) {
        return move(id, TenantStatus.OFFBOARDING, null, actor, null);
    }

    private Tenant move(String id, TenantStatus next, String reason, String actor, TenantStatus requiredFrom) {
        if (next == TenantStatus.SUSPENDED && (reason == null || reason.isBlank() || reason.length() > REASON_MAX)) {
            throw new AppException(ErrorCode.FIELD_INVALID, "reason: must be 1 to 500 characters");
        }
        return tx.execute(status -> {
            Tenant[] before = new Tenant[1];
            Tenant moved = store.update(id, current -> {
                before[0] = current;
                if (!current.status().canMoveTo(next) || (requiredFrom != null && current.status() != requiredFrom)) {
                    throw conflict(current);
                }
                Tenant moving = current.withStatus(next, next == TenantStatus.SUSPENDED ? reason : null,
                        next == TenantStatus.OFFBOARDING ? clock.instant() : current.offboardingStartedAt());
                return next == TenantStatus.REMOVED ? moving.withRemovedAt(clock.instant()) : moving;
            });
            if (next == TenantStatus.OFFBOARDING) {
                if (before[0].status() == TenantStatus.PROVISIONING) {
                    // The engine runs the first open process of a tenant: provisioning would go before the offboarding.
                    steps.supersede(id, Process.PROVISION, SUPERSEDED, clock.instant());
                }
                steps.start(id, Process.OFFBOARD, Processes.OFFBOARD);
            }
            events.published(moved);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("from", before[0].status().json());
            detail.put("to", next.json());
            if (moved.statusReason() != null) {
                detail.put("reason", moved.statusReason());
            }
            history.record(id, actor, action(before[0].status(), next), detail);
            return moved;
        });
    }

    private static String action(TenantStatus from, TenantStatus to) {
        return switch (to) {
            case SUSPENDED -> "suspended";
            case ACTIVE -> from == TenantStatus.SUSPENDED ? "resumed" : "activated";
            case OFFBOARDING -> "offboarding-started";
            case REMOVED -> "removed";
            case PROVISIONING -> "provisioning";
        };
    }

    private static AppException conflict(Tenant tenant) {
        return new AppException(ErrorCode.CONFLICT, "tenant " + tenant.id() + " is " + tenant.status().json());
    }

    /**
     * Changes the plain settings and the custom hosts, and publishes the result (not while provisioning, R2). A removed
     * tenant cannot change, and once offboarding has begun its policy cannot. When the hosts of a realm tenant whose
     * identity exists change, the identity provider is told after the change is stored ({@link HostsChanged}); before the
     * identity step is done it is not, because that step uses the hosts as they are then. A change also tells it again
     * while the last attempt failed, so sending the same hosts once more recovers a failed sync.
     *
     * @throws AppException {@code FIELD_INVALID}, {@code NOT_FOUND}, {@code CONFLICT}
     */
    public Updated update(String id, TenantPatch patch, String actor) {
        List<String> violations = patch.violations();
        if (!violations.isEmpty()) {
            throw new AppException(ErrorCode.FIELD_INVALID, String.join("; ", violations));
        }
        Tenant[] before = new Tenant[1];
        Tenant stored = tx.execute(status -> {
            Tenant changed = store.update(id, current -> {
                if (current.status() == TenantStatus.REMOVED
                        || (current.status() == TenantStatus.OFFBOARDING && patch.offboarding() != null)) {
                    throw conflict(current);
                }
                before[0] = current;
                return patch.applyTo(current, settings);
            });
            if (changed.status() != TenantStatus.PROVISIONING) {
                events.published(changed);
            }
            history.record(id, actor, "updated", Map.of("fields", patch.fields()));
            return changed;
        });
        boolean leaving = stored.status() == TenantStatus.OFFBOARDING || stored.status() == TenantStatus.REMOVED;
        if (!leaving && stored.identity().realm() != null
                && (!stored.hosts().equals(before[0].hosts()) || history.lastSyncFailed(id))) {
            return new Updated(stored, hostsChanged.run(stored));
        }
        return new Updated(stored, null);
    }

    /**
     * A stored change and what the identity provider did about it.
     *
     * @param tenant  the tenant as stored
     * @param warning null, or why the identity provider was not given the hosts (they are stored all the same)
     */
    public record Updated(Tenant tenant, String warning) {
    }

    /**
     * Places the tenant's data of one context in another database: the record only, the runbook (T§7) moves the data.
     * Allowed while suspended.
     *
     * @throws AppException {@code FIELD_INVALID} for an unknown context or database, or two contexts in one database
     *                      (R11); {@code CONFLICT} when the tenant is not suspended
     */
    public Tenant place(String id, String context, String database, String actor) {
        if (!settings.contexts().containsKey(context)) {
            throw new AppException(ErrorCode.FIELD_INVALID, "context: not a known context");
        }
        if (database == null || !settings.databases().containsKey(database)) {
            throw new AppException(ErrorCode.FIELD_INVALID, "database: not a known database");
        }
        return tx.execute(status -> {
            Tenant moved = store.update(id, current -> {
                if (current.status() != TenantStatus.SUSPENDED) {
                    throw conflict(current);
                }
                Map<String, Placement> placements = new LinkedHashMap<>(current.placements());
                Placement old = placements.get(context);
                placements.put(context, new Placement(database, old != null ? old.schema() : Slug.schema(id)));
                if (new LinkedHashSet<>(placements.values().stream().map(Placement::database).toList()).size() != placements.size()) {
                    throw new AppException(ErrorCode.FIELD_INVALID, "placements: two contexts share one database");
                }
                return current.withPlacements(placements);
            });
            events.published(moved);
            history.record(id, actor, "placement-moved", Map.of("context", context, "database", database));
            return moved;
        });
    }

    /**
     * Puts every failed step of the tenant back to pending; the engine resumes at the next look.
     *
     * @throws AppException {@code NOT_FOUND}; {@code CONFLICT} when no step has failed
     */
    public void retry(String id, String actor) {
        tx.executeWithoutResult(status -> {
            store.get(id);
            if (!steps.retry(id)) {
                throw new AppException(ErrorCode.CONFLICT, "tenant " + id + " has no failed step");
            }
            history.record(id, actor, "retried", null);
        });
    }

    /**
     * Confirms that the export was handed over (R6): who and when are recorded, with the note, and the waiting
     * {@code handover} step is due at once.
     *
     * @param note 0 to 500 characters; null is none
     * @throws AppException {@code NOT_FOUND}; {@code FIELD_INVALID} for a note over 500 characters; {@code CONFLICT} unless the
     *                      tenant's {@code handover} step is waiting
     */
    public Tenant handOver(String id, String note, String actor) {
        if (note != null && note.length() > REASON_MAX) {
            throw new AppException(ErrorCode.FIELD_INVALID, "note: must be at most 500 characters");
        }
        return tx.execute(status -> {
            store.findLocked(id).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "tenant: " + id + " does not exist"));
            boolean waiting = steps.find(id, Process.OFFBOARD, "handover").filter(row -> row.state() == StepState.WAITING).isPresent();
            if (!waiting) {
                throw new AppException(ErrorCode.CONFLICT, "tenant " + id + " is not waiting for a hand-over");
            }
            Tenant handed = store.update(id, current -> current.withHandedOverAt(clock.instant()));
            store.setHandedOverBy(id, actor);
            history.record(id, actor, "handed-over", note == null ? null : Map.of("note", note));
            steps.wake(id, Process.OFFBOARD, "handover");
            return handed;
        });
    }

    /**
     * Gives up on a failed export (T§5.6): the OFFBOARD {@code export} step is marked skipped with the reason, the history
     * records {@code EXPORT_SKIPPED} with who and why, and the engine goes on. With the export skipped there is nothing to hand
     * over, so the {@code handover} step skips and the {@code grace} step waits for the grace period alone. For a service
     * that never answers or always answers failed, when a person has decided the tenant's data leaves without an export.
     *
     * @param reason why, 1 to 500 characters, kept in the step's detail and the history
     * @throws AppException {@code NOT_FOUND}; {@code FIELD_INVALID} for a missing or over-long reason; {@code CONFLICT} unless
     *                      the tenant's OFFBOARD {@code export} step has failed
     */
    public void skipExport(String id, String reason, String actor) {
        if (reason == null || reason.isBlank() || reason.length() > REASON_MAX) {
            throw new AppException(ErrorCode.FIELD_INVALID, "reason: must be 1 to 500 characters");
        }
        tx.executeWithoutResult(status -> {
            store.findLocked(id).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "tenant: " + id + " does not exist"));
            if (!steps.skipFailed(id, Process.OFFBOARD, "export", "skipped by " + actor + ": " + reason, clock.instant())) {
                throw new AppException(ErrorCode.CONFLICT, "tenant " + id + " has no failed export to skip");
            }
            history.record(id, actor, "EXPORT_SKIPPED", Map.of("reason", reason));
        });
    }

    /**
     * Writes every published tenant to the outbox again, in one transaction, so a consumer that lost its copy
     * rebuilds it. A removed tenant is written too, with its removed state, as proof: it is never tombstoned, and a
     * consumer that reads it drops the tenant again.
     *
     * @return how many were written
     */
    public int republish() {
        return tx.execute(status -> {
            List<Tenant> published = new ArrayList<>(store.listPublished());
            published.forEach(events::published);
            return published.size();
        });
    }
}
