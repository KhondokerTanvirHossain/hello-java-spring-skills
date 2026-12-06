package com.elioo.flags.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.exception.FeatureNotFoundException;
import org.ff4j.exception.GroupNotFoundException;
import org.ff4j.property.store.PropertyStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;

/**
 * The read API of §5.2, in the contract the clients' refreshers parse: two GET endpoints, answered
 * as plain JSON arrays and never cached; every read goes to the store. Nothing else lives under
 * {@code /ff4j/}: its other paths are 404 (chain 1, §6).
 */
@RestController
public class FlagReadController {

    private final FeatureStore features;
    private final PropertyStore properties;

    public FlagReadController(FeatureStore features, PropertyStore properties) {
        this.features = features;
        this.properties = properties;
    }

    /**
     * A service's features, named by its group; a group with none (or an unknown one) is 404. ff4j's
     * group read leaves out each feature's permissions and custom properties, so every member is read
     * whole: a group is a handful of features.
     */
    @GetMapping("/ff4j/store/groups/{group}")
    public List<FeatureJson> group(@PathVariable String group) {
        Map<String, Feature> members;
        try {
            members = features.readGroup(group);
        } catch (GroupNotFoundException e) {
            throw new AppException(ErrorCode.NOT_FOUND);
        }
        List<FeatureJson> found = members.keySet().stream().map(this::whole).filter(Objects::nonNull)
                .map(FeatureJson::of).toList();
        if (found.isEmpty()) {
            throw new AppException(ErrorCode.NOT_FOUND);
        }
        return found;
    }

    /** The feature with its permissions and properties; null when it was deleted since the group was read. */
    private Feature whole(String uid) {
        try {
            return features.read(uid);
        } catch (FeatureNotFoundException e) {
            return null;
        }
    }

    /** Every property; the client keeps the ones named for its service. */
    @GetMapping("/ff4j/propertyStore/properties")
    public List<PropertyJson> properties() {
        return properties.readAllProperties().values().stream().map(PropertyJson::of).toList();
    }
}
