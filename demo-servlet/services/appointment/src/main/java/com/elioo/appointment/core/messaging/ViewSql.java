package com.elioo.appointment.core.messaging;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The consumer's writes to a {@code <entity>_view} table (spec §5.4), each one statement whose
 * named parameters are the column names ({@code :id}, {@code :source_version}, {@code :<column>}).
 * Every write is conditional on the version, so a replayed or reordered event never brings back
 * older data.
 */
public final class ViewSql {

    /** {@code <schema>.<name>}, or {@code <name>} alone: a tenant's table names no schema under tenancy (P51). */
    private static final Pattern TABLE = Pattern.compile("^([a-z_][a-z0-9_]*\\.)?[a-z_][a-z0-9_]*$");
    private static final Pattern COLUMN = Pattern.compile("^[a-z_][a-z0-9_]*$");
    private static final Set<String> RESERVED = Set.of("id", "source_version", "deleted");
    private static final String NEWER = "WHERE v.source_version < EXCLUDED.source_version";

    private ViewSql() {
    }

    /** Inserts the row, or updates it when the event's version is newer than the row's. */
    public static String upsert(String table, List<String> dataColumns) {
        String target = table(table);
        List<String> columns = columns(dataColumns);
        StringBuilder names = new StringBuilder("id");
        StringBuilder values = new StringBuilder(":id");
        StringBuilder sets = new StringBuilder();
        for (String column : columns) {
            names.append(", ").append(column);
            values.append(", :").append(column);
            sets.append(column).append(" = EXCLUDED.").append(column).append(", ");
        }
        return "INSERT INTO " + target + " AS v (" + names + ", source_version, deleted) VALUES (" + values
                + ", :source_version, false)\n"
                + "ON CONFLICT (id) DO UPDATE SET " + sets
                + "source_version = EXCLUDED.source_version, deleted = false\n"
                + NEWER;
    }

    /**
     * Marks the row deleted: clears the data columns and keeps the version. An id never seen gets
     * a deleted marker row, so an older event arriving later does not bring it back.
     */
    public static String markDeleted(String table, List<String> dataColumns) {
        String target = table(table);
        StringBuilder sets = new StringBuilder();
        for (String column : columns(dataColumns)) {
            sets.append(column).append(" = NULL, ");
        }
        return "INSERT INTO " + target + " AS v (id, source_version, deleted) VALUES (:id, :source_version, true)\n"
                + "ON CONFLICT (id) DO UPDATE SET " + sets
                + "source_version = EXCLUDED.source_version, deleted = true\n"
                + NEWER;
    }

    /** The tombstone: removes the row, only once it is marked deleted. */
    public static String removeTombstoned(String table) {
        return "DELETE FROM " + table(table) + " WHERE id = :id AND deleted = true";
    }

    private static String table(String table) {
        if (table == null || !TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("A view table is [<schema>.]<name>, lower snake_case");
        }
        return table;
    }

    private static List<String> columns(List<String> dataColumns) {
        if (dataColumns == null) {
            throw new IllegalArgumentException("The view's data columns are required");
        }
        for (String column : dataColumns) {
            if (column == null || !COLUMN.matcher(column).matches() || RESERVED.contains(column)) {
                throw new IllegalArgumentException(
                        "A view data column is lower snake_case and not id, source_version or deleted");
            }
        }
        return List.copyOf(dataColumns);
    }
}
