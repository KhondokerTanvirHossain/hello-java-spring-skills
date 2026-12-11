package com.elioo.appointment.core.analytics;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * What a service lets leave its database for analytics (P52, A§5.1): the published file
 * {@code analytics/allowlist.yaml}. A table not listed here never leaves; a column not listed never
 * leaves; a column under {@code hash} leaves as a keyed hash.
 *
 * @param version bumped whenever a published column is dropped, renamed or un-hashed
 * @param tables  the listed tables, by name
 */
public record Allowlist(int version, Map<String, Table> tables) {

    private static final String RESOURCE = "analytics/allowlist.yaml";
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Set<String> ROOT_KEYS = Set.of("version", "tables");
    private static final Set<String> TABLE_KEYS = Set.of("columns", "hash", "reason-identifying");

    /**
     * One listed table.
     *
     * @param columns            every published column, the primary key included
     * @param hash               the columns that leave as a keyed hash, a subset of {@code columns}
     * @param reasonIdentifying  a column that identifies a person and leaves in clear, with the reason it may
     */
    public record Table(List<String> columns, List<String> hash, Map<String, String> reasonIdentifying) {
        public Table {
            columns = List.copyOf(columns);
            hash = List.copyOf(hash);
            reasonIdentifying = Map.copyOf(reasonIdentifying);
        }
    }

    public Allowlist {
        tables = Map.copyOf(tables);
    }

    /** The service's own allowlist from the classpath; empty when it has none (nothing leaves). */
    public static Optional<Allowlist> fromClasspath() {
        try (InputStream in = Allowlist.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            return in == null ? Optional.empty() : Optional.of(load(in));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + RESOURCE, e);
        }
    }

    /**
     * Parses and checks an allowlist.
     *
     * @throws IllegalArgumentException naming the key, for an unknown key, a version below 1, an empty
     *                                  {@code columns}, or a table or column name outside {@code [a-z][a-z0-9_]{0,62}}
     */
    public static Allowlist load(InputStream yaml) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object loaded = new Yaml(new SafeConstructor(options)).load(yaml);
        Map<String, Object> root = asMap(loaded, "allowlist");
        rejectUnknown(root, ROOT_KEYS, "");
        int version = version(root.get("version"));
        Map<String, Object> rawTables = asMap(root.get("tables"), "tables");
        Map<String, Table> tables = new LinkedHashMap<>();
        rawTables.forEach((name, body) -> {
            checkName(name, "tables." + name);
            tables.put(name, table(name, asMap(body, "tables." + name)));
        });
        return new Allowlist(version, tables);
    }

    private static int version(Object value) {
        if (!(value instanceof Integer version) || version < 1) {
            throw new IllegalArgumentException("version must be an integer of at least 1, was " + value);
        }
        return version;
    }

    private static Table table(String name, Map<String, Object> body) {
        String path = "tables." + name;
        rejectUnknown(body, TABLE_KEYS, path + ".");
        List<String> columns = names(body.get("columns"), path + ".columns");
        if (columns.isEmpty()) {
            throw new IllegalArgumentException(path + ".columns must not be empty");
        }
        List<String> hash = names(body.get("hash"), path + ".hash");
        Map<String, String> reasons = new LinkedHashMap<>();
        asMap(body.get("reason-identifying"), path + ".reason-identifying").forEach((column, reason) -> {
            checkName(column, path + ".reason-identifying." + column);
            reasons.put(column, reason == null ? "" : reason.toString());
        });
        return new Table(columns, hash, reasons);
    }

    private static List<String> names(Object value, String path) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException(path + " must be a list");
        }
        List<String> names = new ArrayList<>();
        for (Object item : list) {
            String name = String.valueOf(item);
            checkName(name, path + "." + name);
            names.add(name);
        }
        return names;
    }

    private static void checkName(String name, String path) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(path + " is not a name: it must match [a-z][a-z0-9_]{0,62}");
        }
    }

    private static void rejectUnknown(Map<String, Object> map, Set<String> known, String prefix) {
        for (String key : map.keySet()) {
            if (!known.contains(key)) {
                throw new IllegalArgumentException("unknown key " + prefix + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String path) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(path + " must be a mapping");
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        ((Map<Object, Object>) map).forEach((k, v) -> copy.put(String.valueOf(k), v));
        return copy;
    }
}
