package com.elioo.flags.store;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.ff4j.property.Property;
import org.ff4j.property.store.PropertyStore;
import org.springframework.transaction.support.TransactionOperations;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.audit.TargetType;

/**
 * The property store ff4j and the console use (§5.7): reads pass through; every change is one
 * transaction with its audit row, as in {@link AuditedFeatureStore}. {@code clear()} and
 * {@code createSchema()} are refused.
 */
public final class AuditedPropertyStore implements PropertyStore {

    private final PropertyStore delegate;
    private final AuditTrail audit;
    private final TransactionOperations tx;

    public AuditedPropertyStore(PropertyStore delegate, AuditTrail audit, TransactionOperations tx) {
        this.delegate = delegate;
        this.audit = audit;
        this.tx = tx;
    }

    @Override
    public <T> void createProperty(Property<T> property) {
        change("CREATE", property.getName(), () -> delegate.createProperty(property));
    }

    @Override
    public void updateProperty(String name, String newValue) {
        change("UPDATE", name, () -> delegate.updateProperty(name, newValue));
    }

    @Override
    public <T> void updateProperty(Property<T> property) {
        change("UPDATE", property.getName(), () -> delegate.updateProperty(property));
    }

    @Override
    public void deleteProperty(String name) {
        change("DELETE", name, () -> delegate.deleteProperty(name));
    }

    @Override
    public void importProperties(Collection<Property<?>> properties) {
        tx.executeWithoutResult(status -> {
            for (Property<?> property : properties) {
                if (delegate.existProperty(property.getName())) {
                    updateProperty(property);
                } else {
                    createProperty(property);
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
    public boolean existProperty(String name) {
        return delegate.existProperty(name);
    }

    @Override
    public Property<?> readProperty(String name) {
        return delegate.readProperty(name);
    }

    @Override
    public Property<?> readProperty(String name, Property<?> defaultValue) {
        return delegate.readProperty(name, defaultValue);
    }

    @Override
    public Map<String, Property<?>> readAllProperties() {
        return delegate.readAllProperties();
    }

    @Override
    public Set<String> listPropertyNames() {
        return delegate.listPropertyNames();
    }

    @Override
    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    private void change(String action, String name, Runnable change) {
        Actor actor = Actor.current();
        tx.executeWithoutResult(status -> {
            PropertyState before = stateOf(name);
            change.run();
            audit.record(actor, action, TargetType.PROPERTY, name, before, stateOf(name));
        });
    }

    private PropertyState stateOf(String name) {
        return delegate.existProperty(name) ? PropertyState.of(delegate.readProperty(name)) : null;
    }

    private static UnsupportedOperationException refused(String operation) {
        return new UnsupportedOperationException(operation + " is not available on this server");
    }
}
