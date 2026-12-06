package com.elioo.flags.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.springframework.transaction.support.TransactionOperations;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.audit.TargetType;

/**
 * The feature store ff4j and the console use (§5.5a, §5.7). Reads pass through. Every change runs in
 * one transaction: it reads the state before, changes it through the delegate, reads the state
 * after, and writes one audit row, so a failed audit write undoes the change. A group switch acts
 * feature by feature, so each feature gets its own row, plus one row for the group.
 *
 * <p>{@code clear()} and {@code createSchema()} are refused: Liquibase owns the schema and nothing
 * on a running server may empty it.
 */
public final class AuditedFeatureStore implements FeatureStore {

    private final FeatureStore delegate;
    private final AuditTrail audit;
    private final RegisteredFlags registered;
    private final TransactionOperations tx;

    public AuditedFeatureStore(FeatureStore delegate, AuditTrail audit, RegisteredFlags registered,
            TransactionOperations tx) {
        this.delegate = delegate;
        this.audit = audit;
        this.registered = registered;
        this.tx = tx;
    }

    @Override
    public void create(Feature feature) {
        change("CREATE", feature.getUid(), () -> delegate.create(feature));
    }

    @Override
    public void update(Feature feature) {
        change("UPDATE", feature.getUid(), () -> delegate.update(feature));
    }

    @Override
    public void delete(String uid) {
        change("DELETE", uid, () -> delegate.delete(uid));
    }

    @Override
    public void enable(String uid) {
        change("ENABLE", uid, () -> delegate.enable(uid));
    }

    @Override
    public void disable(String uid) {
        change("DISABLE", uid, () -> delegate.disable(uid));
    }

    @Override
    public void grantRoleOnFeature(String uid, String roleName) {
        change("GRANT_ROLE", uid, () -> delegate.grantRoleOnFeature(uid, roleName));
    }

    @Override
    public void removeRoleFromFeature(String uid, String roleName) {
        change("REMOVE_ROLE", uid, () -> delegate.removeRoleFromFeature(uid, roleName));
    }

    @Override
    public void addToGroup(String uid, String groupName) {
        change("ADD_TO_GROUP", uid, () -> delegate.addToGroup(uid, groupName));
    }

    @Override
    public void removeFromGroup(String uid, String groupName) {
        change("REMOVE_FROM_GROUP", uid, () -> delegate.removeFromGroup(uid, groupName));
    }

    @Override
    public void enableGroup(String groupName) {
        switchGroup(groupName, true);
    }

    @Override
    public void disableGroup(String groupName) {
        switchGroup(groupName, false);
    }

    @Override
    public void importFeatures(Collection<Feature> features) {
        tx.executeWithoutResult(status -> {
            for (Feature feature : features) {
                if (delegate.exist(feature.getUid())) {
                    update(feature);
                } else {
                    create(feature);
                }
            }
        });
    }

    @Override
    public void clear() {
        throw refused("clear");
    }

    @Override
    public void createSchema() {
        throw refused("createSchema");
    }

    @Override
    public boolean exist(String uid) {
        return delegate.exist(uid);
    }

    @Override
    public Feature read(String uid) {
        return delegate.read(uid);
    }

    @Override
    public Map<String, Feature> readAll() {
        return delegate.readAll();
    }

    @Override
    public boolean existGroup(String groupName) {
        return delegate.existGroup(groupName);
    }

    @Override
    public Map<String, Feature> readGroup(String groupName) {
        return delegate.readGroup(groupName);
    }

    @Override
    public Set<String> readAllGroups() {
        return delegate.readAllGroups();
    }

    /** Before, change, after and one row, in one transaction. */
    private void change(String action, String uid, Runnable change) {
        Actor actor = Actor.current();
        tx.executeWithoutResult(status -> {
            FeatureState before = stateOf(uid);
            change.run();
            audit.record(actor, action, TargetType.FEATURE, uid, before, stateOf(uid));
        });
    }

    private FeatureState stateOf(String uid) {
        return delegate.exist(uid) ? FeatureState.of(delegate.read(uid)) : null;
    }

    /**
     * Turns a group on or off one feature at a time. Switching a group on skips the routes the
     * service still marks unreleased, so one click cannot release them.
     */
    private void switchGroup(String group, boolean enable) {
        Actor actor = Actor.current();
        tx.executeWithoutResult(status -> {
            Set<String> members = new TreeSet<>(delegate.readGroup(group).keySet());
            Set<String> unreleased = enable ? registered.unreleasedRoutes(group) : Set.of();
            Consumer<String> switcher = enable ? delegate::enable : delegate::disable;
            List<String> changed = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (String uid : members) {
                if (unreleased.contains(uid)) {
                    skipped.add(uid);
                    continue;
                }
                FeatureState before = stateOf(uid);
                if (before != null && before.enable() != enable) {
                    switcher.accept(uid);
                    audit.record(actor, enable ? "ENABLE" : "DISABLE", TargetType.FEATURE, uid, before, stateOf(uid));
                    changed.add(uid);
                }
            }
            audit.record(actor, enable ? "GROUP_ENABLE" : "GROUP_DISABLE", TargetType.GROUP, group, null,
                    Map.of("changed", changed, "skippedUnreleased", skipped));
        });
    }

    private static UnsupportedOperationException refused(String operation) {
        return new UnsupportedOperationException(operation + " is not available on this server");
    }
}
