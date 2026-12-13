package com.elioo.appointment.core.flags;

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
import org.ff4j.strategy.ServerFilterStrategy;
import org.ff4j.strategy.el.ExpressionFlipStrategy;
import org.ff4j.strategy.time.OfficeHourStrategy;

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
 *       {@code value} (always a string) and {@code fixedValues}; the flags server's
 *       {@code ?service=<name>} answers the same shape, one service's share (F96).</li>
 * </ul>
 * Strategies, as {@link FlagEngine} then treats them:
 * <ul>
 *   <li>a class this service does not have becomes a {@link MissingStrategy}: the feature answers
 *       its plain {@code enable} value (spec §5.2), and the engine logs the class once;</li>
 *   <li>a class that is not a strategy, or refuses its parameters, becomes a
 *       {@link FailedStrategy}: the feature is off (a flag only narrows), and the engine logs the
 *       feature and class once;</li>
 *   <li>ff4j's expression, server-filter and office-hour strategies are not instantiated here (they
 *       keep shared static state or do I/O); they stay a {@link DeferredStrategy} until the engine
 *       builds its own equivalent.</li>
 * </ul>
 * Custom properties of a feature are not read: no evaluation uses them.
 */
public record FlagDocument(Map<String, Feature> features, Map<String, String> properties) {

    /**
     * ff4j-webapi 3.0.0's group endpoint: a service's features are its group, named after
     * {@code spring.application.name}. ff4j answers 404 for a group with no feature left
     * ({@code GroupNotFoundException}), so a refresher reads that 404 as {@link #NO_FEATURES}.
     */
    public static final String GROUP_PATH = "/ff4j/store/groups/{group}";

    /**
     * ff4j-webapi 3.0.0's property store; properties have no group, so {@link #forService} keeps the service's prefix
     * and the tenant overrides of the service's features. Without a filter it answers every property of every
     * service, tenant overrides included.
     */
    public static final String PROPERTIES_PATH = "/ff4j/propertyStore/properties";

    /**
     * What a refresher asks for (F96): the property store filtered by the flags server to one service's share, its
     * {@code <service>.*} switches and the tenant overrides of its group's features, so the answer grows with the
     * service's own flags, not with every service's and every tenant's. {@link #forService} still filters it: a
     * server without the filter answers everything, and the service keeps only its share.
     */
    public static final String SERVICE_PROPERTIES_PATH = PROPERTIES_PATH + "?service={service}";

    /** The group endpoint's answer when the group has no feature: an empty array. */
    public static final String NO_FEATURES = "[]";

    /** No properties: what a refresher parses the group with when the properties call failed (F96). */
    public static final String NO_PROPERTIES = "[]";

    /**
     * 1 MB, the largest answer a refresher reads, on both stacks: one service's flags are a few KB
     * (the fixtures' nine features are 2 KB), so this is hundreds of times that, and it bounds what
     * a misbehaving server or proxy can make the service hold. A larger answer fails the call. The
     * properties answer is the one that can grow: unfiltered it holds every service's switches and
     * every tenant's overrides, which is why a refresher asks for {@link #SERVICE_PROPERTIES_PATH}
     * (F96).
     */
    public static final int MAX_BODY_BYTES = 1024 * 1024;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** ff4j strategies with shared static state or request-path I/O, rebuilt by the engine. */
    static final Set<String> DEFERRED_TYPES = Set.of(ExpressionFlipStrategy.class.getName(),
            ServerFilterStrategy.class.getName(), OfficeHourStrategy.class.getName());

    public FlagDocument {
        features = features == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(features));
        properties = properties == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }

    public static FlagDocument empty() {
        return new FlagDocument(Map.of(), Map.of());
    }

    /**
     * Reads ff4j-webapi 3.0.0 JSON (see the class comment for the endpoints). It fails loudly, so a
     * refresh never swaps in a half-read or misread snapshot: anything but a JSON array (an HTML
     * error page, an error object, {@code {}}) and any feature without a {@code uid} or property
     * without a {@code name} throws. {@code []} is a valid, empty answer.
     *
     * @throws IllegalArgumentException when either document is not that JSON; the message names
     *     the part that failed, never the content. Other runtime exceptions (a Jackson
     *     {@code JacksonException}, for one) can escape too: callers treat any
     *     {@code RuntimeException} as a failed fetch. Log only the exception's class, never its
     *     message chain or cause: a parser error can quote part of the response body.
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

    /**
     * One service's flags, as its refresher fetched them: the features of its group
     * ({@link #GROUP_PATH}) and, of the shared property store ({@link #SERVICE_PROPERTIES_PATH}), only the
     * properties named {@code <service>.*}, the switches it reads, and the tenant overrides
     * ({@link TenantFlagProperty}, {@code tenant.<slug>.<feature>}) of the features of its group.
     * The flags server already answers only those; the filter here keeps a server without the
     * {@code service} filter from handing the service another's flags. Same failure contract as
     * {@link #parse}.
     */
    public static FlagDocument forService(String service, String groupJson, String propertiesJson) {
        FlagDocument all = parse(groupJson, propertiesJson);
        String prefix = service + ".";
        Map<String, String> own = new LinkedHashMap<>();
        all.properties().forEach((name, value) -> {
            if (name.startsWith(prefix)
                    || TenantFlagProperty.featureOf(name).filter(all.features()::containsKey).isPresent()) {
                own.put(name, value);
            }
        });
        return new FlagDocument(all.features(), own);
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
            params.properties().forEach(param -> initParams.put(param.getKey(),
                    param.getValue().isNull() ? null : param.getValue().asString()));
        }
        if (DEFERRED_TYPES.contains(type)) {
            return new DeferredStrategy(type, initParams);
        }
        Class<?> strategyClass;
        try {
            strategyClass = Class.forName(type, false, FlagDocument.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return new MissingStrategy(type);
        }
        if (!FlippingStrategy.class.isAssignableFrom(strategyClass)) {
            return new FailedStrategy(type, "NotAFlippingStrategy");
        }
        try {
            FlippingStrategy strategy = (FlippingStrategy) strategyClass.getDeclaredConstructor().newInstance();
            strategy.init(uid, initParams);
            return strategy;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return new FailedStrategy(type, e.getClass().getSimpleName());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /** A strategy class this service does not have: never narrows, so the feature is its {@code enable}. */
    static final class MissingStrategy extends Placeholder {

        private static final long serialVersionUID = 1L;

        MissingStrategy(String className) {
            super(className);
        }

        @Override
        public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
            return true;
        }
    }

    /** A strategy that could not be configured (wrong type, bad parameters): the feature is off. */
    static final class FailedStrategy extends Placeholder {

        private static final long serialVersionUID = 1L;

        private final String error;

        FailedStrategy(String className, String error) {
            super(className);
            this.error = error;
        }

        String error() {
            return error;
        }

        @Override
        public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
            return false;
        }
    }

    /** One of ff4j's strategies the engine replaces with its own, kept as class name and parameters. */
    static final class DeferredStrategy extends Placeholder {

        private static final long serialVersionUID = 1L;

        private final Map<String, String> initParams;

        DeferredStrategy(String className, Map<String, String> initParams) {
            super(className);
            this.initParams = Collections.unmodifiableMap(new HashMap<>(initParams));
        }

        @Override
        public Map<String, String> getInitParams() {
            return initParams;
        }

        @Override
        public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
            throw new IllegalStateException("Deferred strategy evaluated before FlagEngine built it");
        }
    }

    /** A strategy that stands for a class name and never runs a rule of its own. */
    abstract static sealed class Placeholder implements FlippingStrategy
            permits MissingStrategy, FailedStrategy, DeferredStrategy {

        private static final long serialVersionUID = 1L;

        private final String className;

        Placeholder(String className) {
            this.className = className;
        }

        String className() {
            return className;
        }

        @Override
        public void init(String featureName, Map<String, String> initParam) {
            // nothing to configure
        }

        @Override
        public Map<String, String> getInitParams() {
            return Map.of();
        }
    }
}
