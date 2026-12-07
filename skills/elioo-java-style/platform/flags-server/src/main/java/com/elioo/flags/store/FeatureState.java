package com.elioo.flags.store;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.ff4j.core.Feature;

/** A feature as the audit trail records it: what the console can change, in a stable order. */
public record FeatureState(String uid, boolean enable, String group, String description,
        List<String> permissions, String strategy, Map<String, String> strategyParams) {

    public static FeatureState of(Feature feature) {
        var strategy = feature.getFlippingStrategy();
        Map<String, String> params = strategy == null || strategy.getInitParams() == null
                ? Map.of() : new TreeMap<>(strategy.getInitParams());
        return new FeatureState(feature.getUid(), feature.isEnable(), feature.getGroup(), feature.getDescription(),
                feature.getPermissions() == null ? List.of() : feature.getPermissions().stream().sorted().toList(),
                strategy == null ? null : strategy.getClass().getName(),
                params);
    }
}
