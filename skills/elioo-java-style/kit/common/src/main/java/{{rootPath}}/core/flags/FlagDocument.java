package {{root}}.core.flags;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.core.FlippingExecutionContext;
import org.ff4j.core.FlippingStrategy;
import org.ff4j.strategy.el.ExpressionFlipStrategy;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One fetch of a service's flags (P41, spec §5.2): ff4j features, with their strategies and
 * permissions, and ff4j properties as strings. The refresher builds one per successful fetch and
 * hands it to {@link FlagEngine#replace}.
 *
 * <p>{@link #parse} reads the JSON that ff4j-webapi 3.0.0 answers (pinned from its sources and
 * from its own beans and mapper, test fixtures under {@code src/test/resources/flags/}):
 * <ul>
 *   <li>{@code GET /ff4j/store/features} ({@code FeatureStoreResource#readFeatures}): an array of
 *       {@code FeatureApiBean}: {@code uid}, {@code enable}, {@code description}, {@code group},
 *       {@code permissions}, {@code flippingStrategy} ({@code type} = class name,
 *       {@code initParams}) and {@code customProperties}; null fields are left out;</li>
 *   <li>{@code GET /ff4j/store/groups/{group}} ({@code GroupResource#read}): the same fields,
 *       written by {@code Feature#toJson}, nulls written out;</li>
 *   <li>{@code GET /ff4j/propertyStore/properties} ({@code PropertyStoreResource#readProperties}):
 *       an array of {@code PropertyApiBean}: {@code name}, {@code description}, {@code type},
 *       {@code value} (always a string) and {@code fixedValues}.</li>
 * </ul>
 * A strategy class this service does not have becomes a {@link MissingStrategy}: the feature
 * then answers its plain {@code enable} value, and {@link FlagEngine} logs the class once. ff4j's
 * expression strategy is read straight into {@link LocalExpressionStrategy}, never instantiated.
 * Custom properties of a feature are not read: no evaluation uses them.
 */
public record FlagDocument(Map<String, Feature> features, Map<String, String> properties) {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public FlagDocument {
        features = features == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(features));
        properties = properties == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }

    public static FlagDocument empty() {
        return new FlagDocument(Map.of(), Map.of());
    }

    /**
     * Reads ff4j-webapi 3.0.0 JSON (see the class comment for the endpoints).
     *
     * @throws IllegalArgumentException when either document is not that JSON; the message names
     *     the part that failed, never the content
     */
    public static FlagDocument parse(String featuresJson, String propertiesJson) {
        Map<String, Feature> features = new LinkedHashMap<>();
        for (JsonNode node : array(featuresJson, "features")) {
            Feature feature = feature(node);
            features.put(feature.getUid(), feature);
        }
        Map<String, String> properties = new LinkedHashMap<>();
        for (JsonNode node : array(propertiesJson, "properties")) {
            String name = text(node, "name");
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("ff4j property without a name");
            }
            properties.put(name, text(node, "value"));
        }
        return new FlagDocument(features, properties);
    }

    private static JsonNode array(String json, String part) {
        JsonNode root;
        try {
            root = JSON.readTree(json == null ? "" : json);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("ff4j " + part + " are not JSON", e);
        }
        if (root == null || !root.isArray()) {
            throw new IllegalArgumentException("ff4j " + part + " are not a JSON array");
        }
        return root;
    }

    private static Feature feature(JsonNode node) {
        String uid = text(node, "uid");
        if (uid == null || uid.isBlank()) {
            throw new IllegalArgumentException("ff4j feature without a uid");
        }
        Set<String> permissions = new HashSet<>();
        JsonNode granted = node.get("permissions");
        if (granted != null && granted.isArray()) {
            granted.forEach(permission -> permissions.add(permission.asString()));
        }
        JsonNode enable = node.get("enable");
        Feature feature = new Feature(uid, enable != null && enable.asBoolean(), text(node, "description"),
                text(node, "group"), permissions);
        feature.setFlippingStrategy(strategy(uid, node.get("flippingStrategy")));
        return feature;
    }

    private static FlippingStrategy strategy(String uid, JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String type = text(node, "type");
        if (type == null || type.isBlank()) {
            return null;
        }
        Map<String, String> initParams = new HashMap<>();
        JsonNode params = node.get("initParams");
        if (params != null && params.isObject()) {
            params.properties().forEach(param -> initParams.put(param.getKey(), param.getValue().asString()));
        }
        if (ExpressionFlipStrategy.class.getName().equals(type)) {
            // ff4j's own class would write its static maps here: the engine's equivalent never does
            String expression = initParams.get(ExpressionFlipStrategy.PARAM_EXPRESSION);
            return expression == null ? new MissingStrategy(type) : new LocalExpressionStrategy(expression);
        }
        Class<?> strategyClass;
        try {
            strategyClass = Class.forName(type, false, FlagDocument.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return new MissingStrategy(type);
        }
        if (!FlippingStrategy.class.isAssignableFrom(strategyClass)) {
            return new MissingStrategy(type);
        }
        try {
            FlippingStrategy strategy = (FlippingStrategy) strategyClass.getDeclaredConstructor().newInstance();
            strategy.init(uid, initParams);
            return strategy;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return new MissingStrategy(type);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /**
     * Stands in for a strategy class that cannot run here (absent, not a strategy, or refusing its
     * parameters): it never narrows, so the feature answers its {@code enable} value.
     */
    static final class MissingStrategy implements FlippingStrategy {

        private static final long serialVersionUID = 1L;

        private final String className;

        MissingStrategy(String className) {
            this.className = className;
        }

        String className() {
            return className;
        }

        @Override
        public void init(String featureName, Map<String, String> initParam) {
            // nothing to configure: this strategy never runs a rule
        }

        @Override
        public Map<String, String> getInitParams() {
            return Map.of();
        }

        @Override
        public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
            return true;
        }
    }
}
