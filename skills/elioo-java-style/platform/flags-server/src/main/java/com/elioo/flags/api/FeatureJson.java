package com.elioo.flags.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.ff4j.core.Feature;
import org.ff4j.core.FlippingStrategy;

/**
 * One feature in the shape ff4j-webapi 3.0.0's group endpoint writes ({@code Feature#toJson}),
 * which the clients' refreshers parse (§5.2): a null field is written out, never left out.
 */
public record FeatureJson(String uid, boolean enable, String description, String group, List<String> permissions,
        Strategy flippingStrategy, Map<String, PropertyJson> customProperties) {

    /** A flipping strategy: its class name and its parameters. */
    public record Strategy(String type, Map<String, String> initParams) {
    }

    public static FeatureJson of(Feature feature) {
        FlippingStrategy strategy = feature.getFlippingStrategy();
        Map<String, PropertyJson> custom = new LinkedHashMap<>();
        if (feature.getCustomProperties() != null) {
            new TreeMap<>(feature.getCustomProperties()).forEach((name, property) -> custom.put(name, PropertyJson.of(property)));
        }
        return new FeatureJson(feature.getUid(), feature.isEnable(), feature.getDescription(), feature.getGroup(),
                feature.getPermissions() == null ? List.of() : feature.getPermissions().stream().sorted().toList(),
                strategy == null ? null : new Strategy(strategy.getClass().getName(),
                        strategy.getInitParams() == null ? Map.of() : new TreeMap<>(strategy.getInitParams())),
                custom);
    }
}
