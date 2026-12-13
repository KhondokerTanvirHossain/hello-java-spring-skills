package com.elioo.flags.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.exception.FeatureNotFoundException;
import org.ff4j.exception.GroupNotFoundException;
import org.ff4j.property.Property;
import org.ff4j.property.store.PropertyStore;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;
import com.elioo.flags.store.ServiceProperties;

/**
 * The read API of §5.2, in the contract the clients' refreshers parse: two GET endpoints, answered
 * as plain JSON arrays and never cached; every read goes to the store. Nothing else lives under
 * {@code /ff4j/}: its other paths are 404 (chain 1, §6).
 */
@RestController
public class FlagReadController {

    private final FeatureStore features;
    private final PropertyStore properties;
    private final ServiceProperties serviceProperties;
    private final TransactionOperations snapshot;

    public FlagReadController(FeatureStore features, PropertyStore properties, ServiceProperties serviceProperties,
            PlatformTransactionManager transactions) {
        this.features = features;
        this.properties = properties;
        this.serviceProperties = serviceProperties;
        TransactionTemplate readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);
        readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot = readOnly;
    }

    /**
     * A service's features, named by its group; a group with none (or an unknown one) is 404. ff4j's
     * group read leaves out each feature's permissions and custom properties, so every member is read
     * whole: a group is a handful of features. The group and its members are read in one read-only
     * {@code REPEATABLE READ} transaction: one pool connection for the whole answer, not one per query,
     * and one snapshot, so a group switched while it is read is never answered half switched.
     */
    @GetMapping("/ff4j/store/groups/{group}")
    public List<FeatureJson> group(@PathVariable String group) {
        List<FeatureJson> found = snapshot.execute(status -> members(group));
        if (found == null || found.isEmpty()) {
            throw new AppException(ErrorCode.NOT_FOUND);
        }
        return found;
    }

    /** The group's members, whole; empty for a group the store does not have. */
    private List<FeatureJson> members(String group) {
        Map<String, Feature> members;
        try {
            members = features.readGroup(group);
        } catch (GroupNotFoundException e) {
            return List.of();
        }
        return members.keySet().stream().map(this::whole).filter(Objects::nonNull).map(FeatureJson::of).toList();
    }

    /** The feature with its permissions and properties; null when it was deleted since the group was read. */
    private Feature whole(String uid) {
        try {
            return features.read(uid);
        } catch (FeatureNotFoundException e) {
            return null;
        }
    }

    /**
     * The properties a service reads. With {@code service} (the kit's refreshers send their own name), only that
     * service's share ({@link ServiceProperties}): its switches and its features' tenant overrides. Without it, or
     * with a blank one, every property, as before, for a client that does not send it: a blank name is no service,
     * and answering none would empty a client's switches. Either way the client keeps only the ones for its service.
     */
    @GetMapping("/ff4j/propertyStore/properties")
    public List<PropertyJson> properties(@RequestParam(required = false) String service) {
        Collection<Property<?>> found = service == null || service.isBlank() ? properties.readAllProperties().values()
                : serviceProperties.of(service);
        return found.stream().map(PropertyJson::of).toList();
    }
}
