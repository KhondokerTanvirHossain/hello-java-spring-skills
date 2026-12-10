package com.elioo.flags.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * What a service registers (§5.3): its route flags, each with its release state, and its switches,
 * each with its variants and default. {@link #violations()} checks it against the store's columns
 * before anything is written, so a name or a list too long for them is a 400, never a database error.
 */
public record RegistrationRequest(String service, List<Route> routes, List<Switch> switches) {

    /** ff4j's uid and property-name columns ({@code FEAT_UID}, {@code PROPERTY_ID}). */
    static final int MAX_NAME = 100;
    /** ff4j's {@code CURRENTVALUE} column: a variant may become the switch's value. */
    static final int MAX_VARIANT = 255;
    /** ff4j's {@code FIXEDVALUES} column, where the variants are stored as {@code "a, b"} ({@link #storedLength}). */
    static final int MAX_FIXED_VALUES = 1000;

    /**
     * The rule for a character ff4j's console could run as markup or script: its web pages write route
     * flags, switch names and variants into HTML and {@code onclick} strings unescaped, under a CSP
     * that allows inline script, so a registered name must never carry one.
     */
    static final String UNSAFE_RULE = "must not contain < > \" ' \\ & ` or a control character";

    private static final String UNSAFE_CHARACTERS = "<>\"'\\&`";

    private static final Pattern SERVICE = Pattern.compile("^[a-z][a-z0-9-]{0,62}$");
    private static final String ROUTE_PREFIX = "route.";
    /** The name of the tenant overrides' properties ({@code tenant.<slug>.<route>}): no service may take it. */
    private static final String RESERVED_SERVICE = "tenant";

    /** A route flag ({@code route.<METHOD>.<pattern>}); {@code released} is false while the route is {@code @Unreleased}. */
    public record Route(String flag, Boolean released) {
    }

    /** A switch ({@code <service>.<name>}), created as a string property whose fixed values are the variants. */
    public record Switch(String name, List<String> variants, @JsonProperty("default") String defaultVariant) {
    }

    /**
     * Every rule the request breaks, as {@code "field: rule"} (for example
     * {@code "routes[3].flag: longer than 100 characters"}); empty when it is valid. A violation names
     * the field, never its value.
     */
    public List<String> violations() {
        List<String> violations = new ArrayList<>();
        if (service == null || !SERVICE.matcher(service).matches()) {
            violations.add("service: must be a lower-case letter, then up to 62 of a-z, 0-9 and -");
        } else if (RESERVED_SERVICE.equals(service)) {
            violations.add("service: reserved");
        }
        if (routes == null) {
            violations.add("routes: must not be null");
        } else {
            checkRoutes(violations);
        }
        if (switches == null) {
            violations.add("switches: must not be null");
        } else {
            checkSwitches(violations);
        }
        return violations;
    }

    private void checkRoutes(List<String> violations) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < routes.size(); i++) {
            Route route = routes.get(i);
            String field = "routes[" + i + "]";
            if (route == null) {
                violations.add(field + ": must not be null");
                continue;
            }
            String flag = route.flag();
            if (flag == null || !flag.startsWith(ROUTE_PREFIX)) {
                violations.add(field + ".flag: must start with " + ROUTE_PREFIX);
            } else if (hasUnsafe(flag)) {
                violations.add(field + ".flag: " + UNSAFE_RULE);
            } else if (flag.length() > MAX_NAME) {
                violations.add(field + ".flag: longer than " + MAX_NAME + " characters");
            } else if (!seen.add(flag)) {
                violations.add(field + ".flag: duplicate");
            }
            if (route.released() == null) {
                violations.add(field + ".released: must not be null");
            }
        }
    }

    private void checkSwitches(List<String> violations) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < switches.size(); i++) {
            Switch item = switches.get(i);
            String field = "switches[" + i + "]";
            if (item == null) {
                violations.add(field + ": must not be null");
                continue;
            }
            String name = item.name();
            if (name == null || service == null || !name.startsWith(service + ".")) {
                violations.add(field + ".name: must start with the service and a dot");
            } else if (hasUnsafe(name)) {
                violations.add(field + ".name: " + UNSAFE_RULE);
            } else if (name.length() > MAX_NAME) {
                violations.add(field + ".name: longer than " + MAX_NAME + " characters");
            } else if (!seen.add(name)) {
                violations.add(field + ".name: duplicate");
            }
            checkVariants(item, field, violations);
        }
    }

    private static void checkVariants(Switch item, String field, List<String> violations) {
        List<String> variants = item.variants();
        if (variants == null || variants.isEmpty()) {
            violations.add(field + ".variants: must not be empty");
            return;
        }
        Set<String> seen = new HashSet<>();
        for (int j = 0; j < variants.size(); j++) {
            String variant = variants.get(j);
            String variantField = field + ".variants[" + j + "]";
            if (variant == null || variant.isBlank()) {
                violations.add(variantField + ": must not be blank");
            } else if (!variant.equals(variant.strip())) {
                // ff4j trims each fixed value when it reads them back, so "x " would never match its own value.
                violations.add(variantField + ": must not start or end with a space");
            } else if (hasUnsafe(variant)) {
                violations.add(variantField + ": " + UNSAFE_RULE);
            } else if (variant.length() > MAX_VARIANT) {
                violations.add(variantField + ": longer than " + MAX_VARIANT + " characters");
            } else if (variant.indexOf(',') >= 0) {
                violations.add(variantField + ": must not contain a comma");
            } else if (!seen.add(variant)) {
                violations.add(variantField + ": duplicate");
            }
        }
        if (storedLength(variants) > MAX_FIXED_VALUES) {
            violations.add(field + ".variants: longer than " + MAX_FIXED_VALUES + " characters as stored");
        }
        if (item.defaultVariant() == null || !variants.contains(item.defaultVariant())) {
            violations.add(field + ".default: must be one of the variants");
        }
    }

    /** Whether the value holds a character {@link #UNSAFE_RULE} refuses. */
    private static boolean hasUnsafe(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (UNSAFE_CHARACTERS.indexOf(c) >= 0 || Character.isISOControl(c)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The length of the variants in ff4j's {@code FIXEDVALUES} column. ff4j's JDBC store writes the
     * set's {@code toString()} without its brackets: the values separated by a comma and a space,
     * two characters each. A null counts as empty.
     */
    static int storedLength(Iterable<String> variants) {
        int length = -2;
        for (String variant : variants) {
            length += 2 + (variant == null ? 0 : variant.length());
        }
        return Math.max(length, 0);
    }
}
