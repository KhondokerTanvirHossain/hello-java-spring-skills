package com.elioo.appointment.core.analytics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The tables and columns the changelogs leave behind (P52 R10), read statically, with no database: the
 * formatted-SQL subset GUIDE §10 allows. It follows the master changelogs through include and
 * includeAll, in the order plan 1 applies them, and replays CREATE TABLE and ALTER TABLE (ADD, DROP, RENAME
 * COLUMN, ALTER COLUMN ... TYPE, RENAME TO) and DROP TABLE. The schema qualifier is dropped and each table remembers
 * the folder it was created from, and each column its type as written (lower case, spaces trimmed), so a retype can be seen.
 */
final class ChangelogSchema {

    /** The master changelogs in apply order; each is read only when present under the resources root. */
    static final List<String> MASTERS = List.of(
            "db/changelog/db.changelog-master.yaml",
            "db/changelog/ref/db.changelog-ref.yaml",
            "db/changelog/platform/db.changelog-platform.yaml",
            "db/changelog/tenant/db.changelog-tenant.yaml");

    static final String ROOT_FOLDER = "root";

    private static final Set<String> FOLDERS = Set.of("tenant", "ref", "platform");
    private static final String IDENT = "\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$]*";
    private static final String QNAME = "(?:" + IDENT + ")(?:\\s*\\.\\s*(?:" + IDENT + "))*";
    private static final Pattern CHANGESET = Pattern.compile("(?m)^[ \\t]*--[ \\t]*changeset[ \\t]+(\\S+)");
    private static final Pattern CREATE = Pattern.compile(
            "(?is)^\\s*create\\s+(?:unlogged\\s+)?table\\s+(?:if\\s+not\\s+exists\\s+)?(" + QNAME + ")\\s*\\(");
    private static final Pattern DROP_TABLE = Pattern.compile(
            "(?is)^\\s*drop\\s+table\\s+(?:if\\s+exists\\s+)?(" + QNAME + "(?:\\s*,\\s*" + QNAME + ")*)(?:\\s+(?:cascade|restrict))?\\s*$");
    private static final Pattern ALTER = Pattern.compile(
            "(?is)^\\s*alter\\s+table\\s+(?:only\\s+)?(?:if\\s+exists\\s+)?(" + QNAME + ")\\s+(.*)$");
    private static final Pattern PRIMARY_KEY_LIST = Pattern.compile("(?is)\\bprimary\\s+key\\s*\\(([^)]*)\\)");
    private static final Pattern INLINE_PRIMARY_KEY = Pattern.compile("(?is)\\bprimary\\s+key\\b");
    private static final Pattern FIRST_WORD = Pattern.compile("(?is)^\\s*(" + IDENT + ")");
    private static final Pattern ADD_PRIMARY_KEY = Pattern.compile(
            "(?is)^add\\s+(?:constraint\\s+(?:" + IDENT + ")\\s+)?primary\\s+key\\s*\\(([^)]*)\\)");
    private static final Pattern ADD_OTHER_CONSTRAINT = Pattern.compile(
            "(?is)^add\\s+(?:constraint\\b|foreign\\s+key|unique\\b|check\\b|exclude\\b)");
    private static final Pattern ADD_COLUMN = Pattern.compile(
            "(?is)^add\\s+(?:column\\s+)?(?:if\\s+not\\s+exists\\s+)?(" + IDENT + ")\\b");
    private static final Pattern ALTER_COLUMN_TYPE = Pattern.compile(
            "(?is)^alter\\s+(?:column\\s+)?(" + IDENT + ")\\s+(?:set\\s+data\\s+)?type\\s+(.*)$");
    private static final Pattern TYPE_END = Pattern.compile(
            "(?is)\\b(?:not\\s+null|null|default|primary|references|unique|check|constraint|generated|collate|using)\\b");
    private static final Pattern DROP_COLUMN = Pattern.compile(
            "(?is)^drop\\s+column\\s+(?:if\\s+exists\\s+)?(" + IDENT + ")\\b");
    private static final Pattern DROP_CONSTRAINT = Pattern.compile(
            "(?is)^drop\\s+constraint\\s+(?:if\\s+exists\\s+)?(" + IDENT + ")\\b");
    private static final Pattern RENAME_TABLE = Pattern.compile("(?is)^rename\\s+to\\s+(" + QNAME + ")\\s*$");
    private static final Pattern RENAME_CONSTRAINT = Pattern.compile("(?is)^rename\\s+constraint\\b");
    private static final Pattern RENAME_COLUMN = Pattern.compile(
            "(?is)^rename\\s+(?:column\\s+)?(" + IDENT + ")\\s+to\\s+(" + IDENT + ")\\s*$");
    private static final Pattern BENIGN = Pattern.compile(
            "(?is)^(?:alter\\s+(?:column\\s+)?" + "(?:" + IDENT + ")\\b"
                    + "|(?:enable|disable|force|no\\s+force)\\s+row\\s+level\\s+security"
                    + "|(?:enable|disable)\\s+trigger\\b|owner\\s+to\\b|replica\\s+identity\\b"
                    + "|validate\\s+constraint\\b|set\\s*\\(|reset\\s*\\(|set\\s+(?:logged|unlogged|tablespace)\\b)");

    /**
     * One table as the changelogs leave it.
     *
     * @param folder     {@code tenant}, {@code ref}, {@code platform} or {@code root}: where it was created
     * @param columns    its columns
     * @param primaryKey its primary key columns, empty when it has none
     * @param types      each column's type as the changelogs last wrote it, lower case ({@code numeric(10,2)},
     *                   {@code timestamp with time zone}): a type this reader cannot find is an empty string
     */
    record TableShape(String folder, Set<String> columns, List<String> primaryKey, Map<String, String> types) {
    }

    private static final class Table {
        private final String folder;
        private final Set<String> columns = new LinkedHashSet<>();
        private final Map<String, String> types = new LinkedHashMap<>();
        private List<String> primaryKey = List.of();

        Table(String folder) {
            this.folder = folder;
        }

        TableShape shape() {
            return new TableShape(folder, Set.copyOf(columns), List.copyOf(primaryKey), Map.copyOf(types));
        }
    }

    private final Map<String, Table> tables = new LinkedHashMap<>();
    private final Map<String, String> unreadable = new LinkedHashMap<>();
    private final Path resources;

    private ChangelogSchema(Path resources) {
        this.resources = resources;
    }

    /** Reads the masters that exist under {@code resources} (a {@code src/main/resources} folder). */
    static ChangelogSchema read(Path resources) {
        ChangelogSchema schema = new ChangelogSchema(resources);
        for (String master : MASTERS) {
            if (Files.isRegularFile(resources.resolve(master))) {
                schema.readFile(master);
            }
        }
        return schema;
    }

    /**
     * A table by its unqualified name.
     *
     * @throws IllegalStateException naming the changeset, when an ALTER TABLE on it was in a form this reader cannot replay
     */
    Optional<TableShape> table(String name) {
        String blocked = unreadable.get(name);
        if (blocked != null) {
            throw new IllegalStateException("changeset " + blocked + " has an ALTER TABLE on " + name
                    + " that the analytics check cannot read; use ADD COLUMN, DROP COLUMN, RENAME COLUMN or RENAME TO");
        }
        return Optional.ofNullable(tables.get(name)).map(Table::shape);
    }

    private void readFile(String relative) {
        String text = readText(resources.resolve(relative));
        if (relative.endsWith(".sql")) {
            readSql(relative, text);
        } else {
            readYaml(relative, text);
        }
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read changelog " + file, e);
        }
    }

    private void readYaml(String relative, String text) {
        LoaderOptions options = new LoaderOptions();
        Object loaded = new Yaml(new SafeConstructor(options)).load(text);
        if (!(loaded instanceof Map<?, ?> root) || !(root.get("databaseChangeLog") instanceof List<?> entries)) {
            return;
        }
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> map)) {
                continue;
            }
            if (map.get("include") instanceof Map<?, ?> include && include.get("file") != null) {
                boolean relativeToFile = Boolean.TRUE.equals(include.get("relativeToChangelogFile"));
                String file = include.get("file").toString();
                readFile(relativeToFile ? sibling(relative, file) : file);
            } else if (map.get("includeAll") instanceof Map<?, ?> all && all.get("path") != null) {
                includeAll(all.get("path").toString());
            }
        }
    }

    private static String sibling(String relative, String file) {
        int slash = relative.lastIndexOf('/');
        return slash < 0 ? file : relative.substring(0, slash + 1) + file;
    }

    private void includeAll(String path) {
        Path dir = resources.resolve(path);
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("includeAll path " + path + " is not a folder under " + resources);
        }
        String prefix = path.endsWith("/") ? path : path + "/";
        List<String> files = new ArrayList<>();
        try (Stream<Path> list = Files.list(dir)) {
            list.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".sql") || n.endsWith(".yaml") || n.endsWith(".yml"))
                    .sorted().forEach(files::add);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + dir, e);
        }
        files.forEach(f -> readFile(prefix + f));
    }

    private void readSql(String relative, String text) {
        String folder = folderOf(relative);
        Matcher header = CHANGESET.matcher(text);
        List<int[]> spans = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        while (header.find()) {
            ids.add(header.group(1));
            spans.add(new int[] {header.start(), header.end()});
        }
        if (ids.isEmpty()) {
            apply(folder, relative + " (no changeset)", text);
            return;
        }
        for (int i = 0; i < ids.size(); i++) {
            int end = i + 1 < ids.size() ? spans.get(i + 1)[0] : text.length();
            apply(folder, relative + " " + ids.get(i), text.substring(spans.get(i)[1], end));
        }
    }

    private static String folderOf(String relative) {
        String inside = relative.startsWith("db/changelog/") ? relative.substring("db/changelog/".length()) : relative;
        int slash = inside.indexOf('/');
        String first = slash < 0 ? "" : inside.substring(0, slash);
        return FOLDERS.contains(first) ? first : ROOT_FOLDER;
    }

    private void apply(String folder, String changeset, String sql) {
        for (String statement : statements(sql)) {
            applyStatement(folder, changeset, statement);
        }
    }

    private void applyStatement(String folder, String changeset, String statement) {
        Matcher create = CREATE.matcher(statement);
        if (create.find()) {
            create(folder, name(create.group(1)), statement.substring(create.end()));
            return;
        }
        Matcher drop = DROP_TABLE.matcher(statement);
        if (drop.matches()) {
            for (String qualified : splitTop(drop.group(1), ',')) {
                String name = name(qualified);
                tables.remove(name);
                unreadable.remove(name);
            }
            return;
        }
        Matcher alter = ALTER.matcher(statement);
        if (alter.matches()) {
            alter(changeset, name(alter.group(1)), alter.group(2));
        }
    }

    private void create(String folder, String name, String afterParen) {
        Table table = new Table(folder);
        int close = closingParen(afterParen);
        for (String item : splitTop(afterParen.substring(0, close), ',')) {
            Matcher first = FIRST_WORD.matcher(item);
            if (!first.find()) {
                continue;
            }
            String word = first.group(1).toLowerCase(Locale.ROOT);
            Matcher pk = PRIMARY_KEY_LIST.matcher(item);
            switch (word) {
                case "constraint", "primary" -> {
                    if (pk.find()) {
                        table.primaryKey = names(pk.group(1));
                    }
                }
                case "foreign", "unique", "check", "exclude", "like" -> { }
                default -> {
                    String column = name(first.group(1));
                    table.columns.add(column);
                    table.types.put(column, typeOf(item.substring(first.end())));
                    if (INLINE_PRIMARY_KEY.matcher(item).find()) {
                        table.primaryKey = List.of(column);
                    }
                }
            }
        }
        tables.put(name, table);
        unreadable.remove(name);
    }

    private void alter(String changeset, String name, String actions) {
        Table table = tables.get(name);
        if (table == null) {
            return;
        }
        String current = name;
        for (String raw : splitTop(actions, ',')) {
            String action = raw.trim();
            if (action.isEmpty()) {
                continue;
            }
            String renamedTo = alterOne(table, action);
            if (renamedTo == null) {
                unreadable.put(current, changeset);
            } else if (!renamedTo.isEmpty()) {
                tables.remove(current);
                tables.put(renamedTo, table);
                current = renamedTo;
            }
        }
    }

    /** Applies one ALTER TABLE action; returns "" when done, the new name for a table rename, null when unreadable. */
    private static String alterOne(Table table, String action) {
        Matcher m = ADD_PRIMARY_KEY.matcher(action);
        if (m.find()) {
            table.primaryKey = names(m.group(1));
            return "";
        }
        m = ALTER_COLUMN_TYPE.matcher(action);
        if (m.find()) {
            String column = name(m.group(1));
            if (table.columns.contains(column)) {
                table.types.put(column, typeOf(m.group(2)));
            }
            return "";
        }
        if (ADD_OTHER_CONSTRAINT.matcher(action).find() || BENIGN.matcher(action).find()
                || RENAME_CONSTRAINT.matcher(action).find()) {
            return "";
        }
        m = RENAME_TABLE.matcher(action);
        if (m.matches()) {
            return name(m.group(1));
        }
        m = RENAME_COLUMN.matcher(action);
        if (m.matches()) {
            renameColumn(table, name(m.group(1)), name(m.group(2)));
            return "";
        }
        m = DROP_CONSTRAINT.matcher(action);
        if (m.find()) {
            if (name(m.group(1)).endsWith("_pkey")) {
                table.primaryKey = List.of();
            }
            return "";
        }
        m = DROP_COLUMN.matcher(action);
        if (m.find()) {
            table.columns.remove(name(m.group(1)));
            table.types.remove(name(m.group(1)));
            return "";
        }
        m = ADD_COLUMN.matcher(action);
        if (m.find()) {
            table.columns.add(name(m.group(1)));
            table.types.put(name(m.group(1)), typeOf(action.substring(m.end())));
            return "";
        }
        return null;
    }

    private static void renameColumn(Table table, String from, String to) {
        List<String> renamed = new ArrayList<>();
        for (String column : table.columns) {
            renamed.add(column.equals(from) ? to : column);
        }
        table.columns.clear();
        table.columns.addAll(renamed);
        if (table.types.containsKey(from)) {
            table.types.put(to, table.types.remove(from));
        }
        table.primaryKey = table.primaryKey.stream().map(c -> c.equals(from) ? to : c).toList();
    }

    /** A column's type from the text after its name: up to the first constraint word outside parentheses. */
    private static String typeOf(String afterName) {
        Matcher end = TYPE_END.matcher(afterName);
        int stop = afterName.length();
        while (end.find()) {
            int depth = 0;
            for (int i = 0; i < end.start(); i++) {
                depth += afterName.charAt(i) == '(' ? 1 : afterName.charAt(i) == ')' ? -1 : 0;
            }
            if (depth == 0) {
                stop = end.start();
                break;
            }
        }
        return afterName.substring(0, stop).trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")
                .replaceAll("\\s*([(),])\\s*", "$1");
    }

    private static List<String> names(String list) {
        return splitTop(list, ',').stream().map(ChangelogSchema::name).toList();
    }

    /** The last part of a possibly qualified name, unquoted and lower case. */
    private static String name(String qualified) {
        Matcher m = Pattern.compile(IDENT).matcher(qualified.trim());
        String last = qualified.trim();
        while (m.find()) {
            last = m.group();
        }
        return last.replace("\"", "").toLowerCase(Locale.ROOT);
    }

    private static int closingParen(String afterOpen) {
        int depth = 1;
        for (int i = 0; i < afterOpen.length(); i++) {
            i = skipQuoted(afterOpen, i);
            char c = afterOpen.charAt(i);
            depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            if (depth == 0) {
                return i;
            }
        }
        throw new IllegalStateException("unbalanced parentheses in a CREATE TABLE");
    }

    /** Splits on a separator outside quotes and parentheses. */
    private static List<String> splitTop(String text, char separator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            i = skipQuoted(text, i);
            char c = text.charAt(i);
            depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            if (c == separator && depth == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    /** At an opening quote (single, double or dollar), the index of its closing quote; otherwise {@code i}. */
    private static int skipQuoted(String text, int i) {
        char c = text.charAt(i);
        if (c == '\'' || c == '"') {
            int j = i + 1;
            while (j < text.length()) {
                if (text.charAt(j) == c) {
                    if (j + 1 < text.length() && text.charAt(j + 1) == c) {
                        j += 2;
                        continue;
                    }
                    return j;
                }
                j++;
            }
            return text.length() - 1;
        }
        if (c == '$') {
            Matcher tag = Pattern.compile("\\$[A-Za-z_]*\\$").matcher(text);
            if (tag.find(i) && tag.start() == i) {
                int close = text.indexOf(tag.group(), tag.end());
                return close < 0 ? text.length() - 1 : close + tag.group().length() - 1;
            }
        }
        return i;
    }

    /** The statements of a changeset body: comments dropped, split on semicolons outside quotes. */
    static List<String> statements(String sql) {
        StringBuilder current = new StringBuilder();
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '-' && sql.startsWith("--", i)) {
                int eol = sql.indexOf('\n', i);
                i = eol < 0 ? sql.length() : eol;
            } else if (c == '/' && sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? sql.length() : end + 2;
                current.append(' ');
            } else if (c == ';') {
                flush(current, out);
                i++;
            } else {
                int end = skipQuoted(sql, i);
                current.append(sql, i, end + 1);
                i = end + 1;
            }
        }
        flush(current, out);
        return out;
    }

    private static void flush(StringBuilder current, List<String> out) {
        String statement = current.toString().trim();
        if (!statement.isEmpty()) {
            out.add(statement);
        }
        current.setLength(0);
    }
}
