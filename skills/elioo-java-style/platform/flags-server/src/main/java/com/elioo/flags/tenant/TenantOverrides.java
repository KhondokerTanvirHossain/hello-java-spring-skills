package com.elioo.flags.tenant;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.ff4j.core.FeatureStore;
import org.ff4j.property.Property;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.PropertyStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/**
 * A tenant's route overrides (T§5.7), kept as ff4j properties named {@code tenant.<slug>.<feature>}
 * with the value {@code true} or {@code false} and the fixed values {@code {false, true}}: the shape
 * the kit's flags client reads from {@code GET /ff4j/propertyStore/properties?service=<name>}, where a
 * service's answer holds the overrides of its group's features ({@code ServiceProperties}). Every write goes
 * through the audited {@link PropertyStore}, so each is one transaction with its audit row; the actor
 * is whoever the caller bound (the registry for the API, the signed-in user for the console).
 * A slug that does not match {@link #SLUG} is refused by every method, so no prefix this class
 * deletes by can reach another tenant's properties.
 */
@Component
public final class TenantOverrides {

    /** Every override property starts with it; no service may be named {@code tenant}. */
    public static final String PREFIX = "tenant.";

    /** A tenant slug, as the contract defines it. */
    public static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");

    /** ff4j's {@code PROPERTY_ID} column. */
    private static final int MAX_NAME = 100;
    private static final String TRUE = "true";
    private static final String FALSE = "false";

    private final FeatureStore features;
    private final PropertyStore properties;
    private final TransactionOperations tx;

    public TenantOverrides(FeatureStore features, PropertyStore properties, TransactionOperations tx) {
        this.features = features;
        this.properties = properties;
        this.tx = tx;
    }

    /** Whether the text is a slug. */
    public static boolean isSlug(String slug) {
        return slug != null && SLUG.matcher(slug).matches();
    }

    /** The property name of a tenant's override of a feature. */
    public static String name(String slug, String feature) {
        String name = PREFIX + slug + "." + feature;
        if (name.length() > MAX_NAME) {
            throw new OverrideRefusedException("overrides." + feature + ": name longer than " + MAX_NAME
                    + " characters");
        }
        return name;
    }

    /** The tenant's overrides: feature uid to value, sorted by uid. */
    public Map<String, Boolean> get(String slug) {
        String prefix = prefix(slug);
        Map<String, Boolean> found = new TreeMap<>();
        for (String name : properties.listPropertyNames()) {
            if (name.startsWith(prefix)) {
                Property<?> property = properties.readProperty(name);
                if (property != null) {
                    found.put(name.substring(prefix.length()), TRUE.equals(property.asString()));
                }
            }
        }
        return found;
    }

    /**
     * Sets the overrides, all or nothing: every feature must be in the store and every property name
     * fit its column, or nothing is written.
     *
     * @throws IllegalArgumentException for a bad slug, a null value, an unknown feature or a long name
     */
    public SetResult set(String slug, Map<String, Boolean> overrides) {
        prefix(slug);
        for (Map.Entry<String, Boolean> entry : overrides.entrySet()) {
            String feature = entry.getKey();
            if (feature == null || entry.getValue() == null) {
                throw new OverrideRefusedException("overrides." + feature + ": must be true or false");
            }
            name(slug, feature);
            if (!features.exist(feature)) {
                throw new OverrideRefusedException("overrides." + feature + ": no such feature");
            }
        }
        return tx.execute(status -> apply(slug, overrides));
    }

    private SetResult apply(String slug, Map<String, Boolean> overrides) {
        int set = 0;
        int unchanged = 0;
        for (Map.Entry<String, Boolean> entry : overrides.entrySet()) {
            String name = name(slug, entry.getKey());
            String value = entry.getValue() ? TRUE : FALSE;
            if (!properties.existProperty(name)) {
                properties.createProperty(new PropertyString(name, value, fixedValues()));
                set++;
            } else if (value.equals(properties.readProperty(name).asString())) {
                unchanged++;
            } else {
                properties.updateProperty(name, value);
                set++;
            }
        }
        return new SetResult(set, unchanged);
    }

    /** Removes one override; nothing happens when there is none. */
    public void clear(String slug, String feature) {
        prefix(slug);
        String name = name(slug, feature);
        tx.executeWithoutResult(status -> {
            if (properties.existProperty(name)) {
                properties.deleteProperty(name);
            }
        });
    }

    /** Removes every property named {@code tenant.<slug>.*}; the count, 0 when there was none. */
    public int removeAll(String slug) {
        String prefix = prefix(slug);
        Integer removed = tx.execute(status -> {
            // A copy: the store's own name set shrinks as each property goes.
            List<String> names = properties.listPropertyNames().stream().filter(name -> name.startsWith(prefix))
                    .toList();
            names.forEach(properties::deleteProperty);
            return names.size();
        });
        return removed == null ? 0 : removed;
    }

    private static String prefix(String slug) {
        if (!isSlug(slug)) {
            throw new OverrideRefusedException("slug: must match [a-z][a-z0-9-]{1,30}");
        }
        return PREFIX + slug + ".";
    }

    private static Set<String> fixedValues() {
        Set<String> values = new LinkedHashSet<>();
        values.add(FALSE);
        values.add(TRUE);
        return values;
    }

    /** What a {@code set} did: overrides created or changed, and overrides already at that value. */
    public record SetResult(int set, int unchanged) {
    }
}
