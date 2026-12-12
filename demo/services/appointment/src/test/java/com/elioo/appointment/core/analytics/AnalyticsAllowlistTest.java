package com.elioo.appointment.core.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The allowlist contract (P52, A§5.1): what a service publishes to analytics is exactly what its
 * {@code analytics/allowlist.yaml} says, it exists, it holds the primary key, it names no person in clear
 * without a reason, it only grows within a version, and a column the lock still publishes is never dropped or
 * retyped by a changelog (Postgres refuses to drop or retype a column a publication lists, and the CDC step runs after
 * the changelogs, so it is two releases). Read statically from the changelogs (R10): no database. Without the file, every test is skipped: no allowlist, nothing leaves.
 *
 * <p>Each rule's test checks the service's own files first, then its rule against a tree built in the test.
 */
@DisplayName("AnalyticsAllowlist")
class AnalyticsAllowlistTest {

    private static final Path SERVICE = Path.of("src/main/resources");
    private static final String ALLOWLIST = "analytics/allowlist.yaml";
    private static final String LOCK = "analytics/allowlist.lock";
    private static final String RAISE = "raise version and run ./gradlew analyticsAllowlistLock";
    private static final String TWO_RELEASES = "Postgres refuses to drop or retype a column a publication lists, "
            + "so it takes two releases. Release 1: remove it from the allowlist, raise the version and run "
            + "./gradlew analyticsAllowlistLock. Release 2, once release 1 is deployed: drop or retype it in the changelog";
    private static final String STALE = "allowlist.lock is stale: run ./gradlew analyticsAllowlistLock";
    private static final Set<String> INFRASTRUCTURE = Set.of("outbox_event", "idempotency_key", "cdc_heartbeat");
    private static final String APPOINTMENT = """
            CREATE TABLE app.appointment (
                id          uuid NOT NULL,
                doctor_id  uuid NOT NULL,
                type        text NOT NULL,
                reason      text,
                created_by  text NOT NULL,
                slot        text,
                user_id     uuid,
                CONSTRAINT appointment_pkey PRIMARY KEY (id)
            );
            """;
    private static final String PLAIN = "id, doctor_id, type";
    private static final Map<String, String> TYPES = Map.of("id", "uuid", "doctor_id", "uuid", "type", "text",
            "reason", "text", "created_by", "text", "slot", "text", "user_id", "uuid");

    @TempDir
    Path tmp;

    @BeforeEach
    void needsAnAllowlist() {
        assumeTrue(Files.isRegularFile(SERVICE.resolve(ALLOWLIST)), "no " + ALLOWLIST + ": nothing leaves");
    }

    // --- the tests ------------------------------------------------------------------------

    @Test
    @DisplayName("the service's own allowlist, lock and changelogs agree on every rule")
    void serviceAllowlistHolds() {
        assertThat(all(subject(SERVICE))).isEmpty();
    }

    @Test
    @DisplayName("a listed table or column that no changelog creates is refused")
    void allowlistedTablesAndColumnsExistInChangelogs() {
        assertServiceHolds(AnalyticsAllowlistTest::existence);
        Subject s = subject(tree(allowlist(1, PLAIN + ", reasonx", "", ""), null, APPOINTMENT));

        assertThat(existence(s)).containsExactly("appointment.reasonx not in the changelogs: add the column to "
                + "the table's changelog or remove it from columns");
        assertThat(existence(subject(tree(allowlist(1, PLAIN, "", "").replace("appointment:", "visit:"),
                null, APPOINTMENT)))).containsExactly("visit is not in the changelogs");
    }

    @Test
    @DisplayName("the primary key must be listed (R1: the replica identity is the key)")
    void primaryKeyColumnsAreAllowlisted() {
        assertServiceHolds(AnalyticsAllowlistTest::primaryKey);
        Subject s = subject(tree(allowlist(1, "doctor_id, type", "", ""), null, APPOINTMENT));

        assertThat(primaryKey(s)).containsExactly("appointment.id is the primary key and must be listed: add it to "
                + "columns (an update or delete is identified by the key)");
    }

    @Test
    @DisplayName("a table with no primary key is refused (R1: Postgres refuses its updates and deletes once published)")
    void tableWithoutAPrimaryKeyIsRefused() {
        Subject s = subject(tree(allowlist(1, "id, type", "", ""), null,
                "CREATE TABLE app.appointment (id uuid NOT NULL, type text NOT NULL);"));

        assertThat(primaryKey(s)).containsExactly("appointment has no primary key: give it one in its changelog, or "
                + "remove it from the allowlist (the replica identity is the key; with none, Postgres refuses the "
                + "table's updates and deletes once the publication lists it)");
    }

    @Test
    @DisplayName("a hashed column must also be listed")
    void hashedColumnsAreAllowlisted() {
        assertServiceHolds(AnalyticsAllowlistTest::hashInColumns);
        Subject s = subject(tree(allowlist(1, "id, type", "doctor_id", ""), null, APPOINTMENT));

        assertThat(hashInColumns(s)).containsExactly("appointment.doctor_id is under hash but not in columns");
    }

    @Test
    @DisplayName("an identifying column in clear needs a reason, or a hash")
    void identifyingColumnsNeedAReason() {
        assertServiceHolds(AnalyticsAllowlistTest::identifying);
        Subject without = subject(tree(allowlist(1, PLAIN + ", created_by", "", ""), null, APPOINTMENT));
        Subject with = subject(tree(allowlist(1, PLAIN + ", created_by", "",
                "created_by: the audit trail the report shows"), null, APPOINTMENT));

        assertThat(identifying(without)).hasSize(1).first().asString().startsWith("appointment.created_by")
                .contains("add it under reason-identifying with a reason");
        assertThat(identifying(with)).isEmpty();
    }

    @Test
    @DisplayName("a person's name in any common spelling, and any *_by column, is identifying")
    void personNameSpellingsAreIdentifying() {
        for (String column : List.of("given_name", "family_name", "surname", "display_name", "preferred_name",
                "nickname", "deleted_by", "approved_by")) {
            Subject s = subject(tree(allowlist(1, PLAIN + ", " + column, "", ""), null, APPOINTMENT));

            assertThat(identifying(s)).as(column).containsExactly("appointment." + column + " looks identifying and "
                    + "would leave in clear: add it under reason-identifying with a reason, or put it under hash");
        }
    }

    @Test
    @DisplayName("an identifying column under hash needs no reason")
    void hashedIdentifyingColumnNeedsNoReason() {
        assertServiceHolds(AnalyticsAllowlistTest::identifying);
        Subject s = subject(tree(allowlist(1, PLAIN + ", user_id", "user_id", ""), null, APPOINTMENT));

        assertThat(identifying(s)).isEmpty();
    }

    @Test
    @DisplayName("a blank reason is no reason")
    void blankReasonIsRefused() {
        assertServiceHolds(AnalyticsAllowlistTest::identifying);
        Subject s = subject(tree(allowlist(1, PLAIN + ", created_by", "", "created_by: '  '"), null, APPOINTMENT));

        assertThat(identifying(s)).containsExactly("appointment.created_by has a blank reason-identifying entry: "
                + "write why this column may leave in clear");
    }

    @Test
    @DisplayName("infrastructure tables and tables shared by every tenant never leave")
    void infrastructureAndSharedTablesAreRefused() {
        assertServiceHolds(AnalyticsAllowlistTest::infrastructure);
        Path dir = tree("""
                version: 1
                tables:
                  outbox_event: {columns: [id]}
                  idempotency_key: {columns: [scope]}
                  cdc_heartbeat: {columns: [id]}
                  country: {columns: [id]}
                  plan_limit: {columns: [id]}
                  appointment: {columns: [id]}
                """, null, APPOINTMENT);
        write(dir, "db/changelog/ref/db.changelog-ref.yaml", """
                databaseChangeLog:
                  - include:
                      file: db/changelog/ref/country.sql
                """);
        write(dir, "db/changelog/ref/country.sql", sql("CREATE TABLE ref.country (id uuid PRIMARY KEY);"));
        write(dir, "db/changelog/platform/db.changelog-platform.yaml", """
                databaseChangeLog:
                  - include:
                      file: db/changelog/platform/plan_limit.sql
                """);
        write(dir, "db/changelog/platform/plan_limit.sql",
                sql("CREATE TABLE platform.plan_limit (id uuid PRIMARY KEY);"));

        assertThat(infrastructure(subject(dir))).containsExactlyInAnyOrder(
                "outbox_event is an infrastructure table and never leaves",
                "idempotency_key is an infrastructure table and never leaves",
                "cdc_heartbeat is an infrastructure table and never leaves",
                "country is a ref/ table, shared by every tenant, and never leaves",
                "plan_limit is a platform/ table, shared by every tenant, and never leaves");
    }

    @Test
    @DisplayName("a column dropped, renamed or un-hashed at the same version asks for a version bump")
    void renamedOrDroppedColumnNeedsVersionBump() {
        assertServiceHolds(AnalyticsAllowlistTest::droppedOrUnhashed);
        Subject s = subject(tree(allowlist(1, "id, doctor_id", "", ""),
                lock(1, "id, doctor_id, type", ""), APPOINTMENT));

        assertThat(droppedOrUnhashed(s)).containsExactly("appointment.type was published at version 1 and is no "
                + "longer listed: " + RAISE);
    }

    @Test
    @DisplayName("a column published hashed and listed plain at the same version asks for a version bump")
    void unhashingAColumnNeedsAVersionBump() {
        assertServiceHolds(AnalyticsAllowlistTest::droppedOrUnhashed);
        Subject s = subject(tree(allowlist(1, PLAIN, "", ""), lock(1, PLAIN, "doctor_id"), APPOINTMENT));

        assertThat(droppedOrUnhashed(s)).containsExactly("appointment.doctor_id was published hashed at version 1 "
                + "and is now listed plain: " + RAISE);
    }

    @Test
    @DisplayName("a raised version allows the rename; only the lock is stale")
    void versionBumpAllowsTheRename() {
        assertServiceHolds(AnalyticsAllowlistTest::lockIsCurrent);
        Subject s = subject(tree(allowlist(2, "id, doctor_id", "", ""),
                lock(1, "id, doctor_id, type", ""), APPOINTMENT));

        assertThat(all(s)).containsExactly(STALE);
    }

    @Test
    @DisplayName("a changelog that drops or renames a column the lock still publishes asks for two releases")
    void changelogDroppingAPublishedColumnNeedsTwoReleases() {
        assertServiceHolds(AnalyticsAllowlistTest::changelogKeepsPublishedColumns);
        Path dir = tree(allowlist(2, "id, doctor_id", "", ""), lock(1, "id, doctor_id, type", "", TYPES), APPOINTMENT);
        write(dir, "db/changelog/drop-type.sql", sql("ALTER TABLE app.appointment DROP COLUMN type;"));
        write(dir, "db/changelog/db.changelog-master.yaml", "databaseChangeLog:\n  - include:\n      file: db/changelog/"
                + "create-table.sql\n  - include:\n      file: db/changelog/drop-type.sql\n");

        assertThat(changelogKeepsPublishedColumns(subject(dir))).hasSize(1).first().asString()
                .startsWith("appointment.type is in allowlist.lock and the changelogs drop it")
                .contains("Release 1: remove it from the allowlist, raise the version")
                .contains("Release 2, once release 1 is deployed: drop or retype it in the changelog");
        write(dir, "db/changelog/drop-type.sql", sql("ALTER TABLE app.appointment RENAME COLUMN type TO kind;"));
        assertThat(changelogKeepsPublishedColumns(subject(dir))).hasSize(1).first().asString()
                .startsWith("appointment.type is in allowlist.lock and the changelogs drop it");
    }

    @Test
    @DisplayName("a changelog that retypes a column the lock still publishes asks for two releases")
    void changelogRetypingAPublishedColumnNeedsTwoReleases() {
        Path dir = tree(allowlist(1, PLAIN, "", ""), lock(1, PLAIN, "", TYPES), APPOINTMENT);
        write(dir, "db/changelog/retype.sql", sql("ALTER TABLE app.appointment ALTER COLUMN type TYPE varchar(20);"));
        write(dir, "db/changelog/db.changelog-master.yaml", "databaseChangeLog:\n  - include:\n      file: db/changelog/"
                + "create-table.sql\n  - include:\n      file: db/changelog/retype.sql\n");

        assertThat(changelogKeepsPublishedColumns(subject(dir))).hasSize(1).first().asString()
                .startsWith("appointment.type is in allowlist.lock as text and the changelogs retype it to varchar(20)")
                .contains("Release 1: remove it from the allowlist");
    }

    @Test
    @DisplayName("a column the lock no longer publishes may be dropped or retyped")
    void unpublishedColumnMayBeDropped() {
        Path dir = tree(allowlist(2, "id, doctor_id", "", ""), lock(2, "id, doctor_id", "", TYPES), APPOINTMENT);
        write(dir, "db/changelog/drop-type.sql", sql("ALTER TABLE app.appointment DROP COLUMN type;\n"
                + "ALTER TABLE app.appointment ALTER COLUMN reason TYPE varchar(20);"));
        write(dir, "db/changelog/db.changelog-master.yaml", "databaseChangeLog:\n  - include:\n      file: db/changelog/"
                + "create-table.sql\n  - include:\n      file: db/changelog/drop-type.sql\n");

        assertThat(changelogKeepsPublishedColumns(subject(dir))).isEmpty();
    }

    @Test
    @DisplayName("the lock records each published column's type, and an unchanged changelog agrees with it")
    void lockRecordsTypes() {
        Subject s = subject(tree(allowlist(1, PLAIN, "", ""), lock(1, PLAIN, "", TYPES), APPOINTMENT));

        assertThat(changelogKeepsPublishedColumns(s)).isEmpty();
        assertThat(lockIsCurrent(s)).isEmpty();
        assertThat(Lock.of(s.allowlist(), s.schema()).types()).containsEntry("appointment.type", "text")
                .containsEntry("appointment.id", "uuid");
    }

    @Test
    @DisplayName("a column added at the same version only asks for the lock")
    void addedColumnOnlyAsksForTheLock() {
        assertServiceHolds(AnalyticsAllowlistTest::lockIsCurrent);
        Subject s = subject(tree(allowlist(1, PLAIN + ", slot", "", ""), lock(1, PLAIN, ""), APPOINTMENT));

        assertThat(all(s)).containsExactly(STALE);
    }

    @Test
    @DisplayName("the version never goes down")
    void versionNeverGoesDown() {
        assertServiceHolds(AnalyticsAllowlistTest::versionMonotonic);
        Subject s = subject(tree(allowlist(1, PLAIN, "", ""), lock(2, PLAIN, ""), APPOINTMENT));

        assertThat(versionMonotonic(s)).containsExactly("version 1 is below allowlist.lock's version 2: "
                + "the version never goes down");
    }

    @Test
    @EnabledIfSystemProperty(named = "analytics.lock.write", matches = "true")
    @DisplayName("writeLock: ./gradlew analyticsAllowlistLock records what the allowlist publishes")
    void writeLock() throws IOException {
        Subject s = subject(SERVICE);
        List<String> refused = new ArrayList<>(versionMonotonic(s));
        refused.addAll(droppedOrUnhashed(s));
        refused.addAll(changelogKeepsPublishedColumns(s));
        if (!refused.isEmpty()) {
            fail("the lock is not written: " + String.join("; ", refused));
        }
        Files.writeString(SERVICE.resolve(LOCK), Lock.of(s.allowlist(), s.schema()).render(), StandardCharsets.UTF_8);
    }

    // --- the rules, each over a Subject ----------------------------------------------------

    private static List<String> all(Subject s) {
        List<String> found = new ArrayList<>();
        for (Function<Subject, List<String>> rule : List.<Function<Subject, List<String>>>of(
                AnalyticsAllowlistTest::existence, AnalyticsAllowlistTest::primaryKey,
                AnalyticsAllowlistTest::hashInColumns, AnalyticsAllowlistTest::identifying,
                AnalyticsAllowlistTest::infrastructure, AnalyticsAllowlistTest::versionMonotonic,
                AnalyticsAllowlistTest::droppedOrUnhashed, AnalyticsAllowlistTest::changelogKeepsPublishedColumns,
                AnalyticsAllowlistTest::lockIsCurrent)) {
            found.addAll(rule.apply(s));
        }
        return found;
    }

    private static void assertServiceHolds(Function<Subject, List<String>> rule) {
        assertThat(rule.apply(subject(SERVICE))).isEmpty();
    }

    private static List<String> existence(Subject s) {
        List<String> found = new ArrayList<>();
        s.allowlist().tables().forEach((name, table) -> {
            Optional<ChangelogSchema.TableShape> shape = s.schema().table(name);
            if (shape.isEmpty()) {
                found.add(name + " is not in the changelogs");
                return;
            }
            for (String column : table.columns()) {
                if (!shape.get().columns().contains(column)) {
                    found.add(name + "." + column + " not in the changelogs: add the column to the table's "
                            + "changelog or remove it from columns");
                }
            }
        });
        return found;
    }

    private static List<String> primaryKey(Subject s) {
        List<String> found = new ArrayList<>();
        s.allowlist().tables().forEach((name, table) -> s.schema().table(name).ifPresent(shape -> {
            if (shape.primaryKey().isEmpty()) {
                found.add(name + " has no primary key: give it one in its changelog, or remove it from the allowlist "
                        + "(the replica identity is the key; with none, Postgres refuses the table's updates and "
                        + "deletes once the publication lists it)");
            }
            for (String key : shape.primaryKey()) {
                if (!table.columns().contains(key)) {
                    found.add(name + "." + key + " is the primary key and must be listed: add it to columns "
                            + "(an update or delete is identified by the key)");
                }
            }
        }));
        return found;
    }

    private static List<String> hashInColumns(Subject s) {
        List<String> found = new ArrayList<>();
        s.allowlist().tables().forEach((name, table) -> {
            for (String column : table.hash()) {
                if (!table.columns().contains(column)) {
                    found.add(name + "." + column + " is under hash but not in columns");
                }
            }
        });
        return found;
    }

    private static List<String> identifying(Subject s) {
        List<String> found = new ArrayList<>();
        s.allowlist().tables().forEach((name, table) -> {
            for (String column : table.columns()) {
                boolean hashed = table.hash().contains(column);
                if (s.looksIdentifying(column) && !hashed && !table.reasonIdentifying().containsKey(column)) {
                    found.add(name + "." + column + " looks identifying and would leave in clear: add it under "
                            + "reason-identifying with a reason, or put it under hash");
                }
            }
            table.reasonIdentifying().forEach((column, reason) -> {
                if (!table.columns().contains(column)) {
                    found.add(name + "." + column + " has a reason-identifying entry but is not in columns");
                } else if (reason.isBlank()) {
                    found.add(name + "." + column + " has a blank reason-identifying entry: write why this "
                            + "column may leave in clear");
                }
            });
        });
        return found;
    }

    private static List<String> infrastructure(Subject s) {
        List<String> found = new ArrayList<>();
        for (String name : s.allowlist().tables().keySet()) {
            if (INFRASTRUCTURE.contains(name)) {
                found.add(name + " is an infrastructure table and never leaves");
                continue;
            }
            s.schema().table(name).map(ChangelogSchema.TableShape::folder)
                    .filter(f -> f.equals("ref") || f.equals("platform"))
                    .ifPresent(f -> found.add(name + " is a " + f + "/ table, shared by every tenant, and never leaves"));
        }
        return found;
    }

    private static List<String> versionMonotonic(Subject s) {
        return s.lock().filter(l -> s.allowlist().version() < l.version())
                .map(l -> "version " + s.allowlist().version() + " is below allowlist.lock's version "
                        + l.version() + ": the version never goes down")
                .stream().toList();
    }

    private static List<String> droppedOrUnhashed(Subject s) {
        List<String> found = new ArrayList<>();
        Optional<Lock> lock = s.lock();
        if (lock.isEmpty() || s.allowlist().version() != lock.get().version()) {
            return found;
        }
        Set<String> listed = Lock.of(s.allowlist(), s.schema()).columns();
        Set<String> hashed = Lock.of(s.allowlist(), s.schema()).hashed();
        for (String column : lock.get().columns()) {
            if (!listed.contains(column)) {
                found.add(column + " was published at version " + lock.get().version()
                        + " and is no longer listed: " + RAISE);
            }
        }
        for (String column : lock.get().hashed()) {
            if (listed.contains(column) && !hashed.contains(column)) {
                found.add(column + " was published hashed at version " + lock.get().version()
                        + " and is now listed plain: " + RAISE);
            }
        }
        return found;
    }

    /**
     * The committed lock is what the last release published. A changelog that drops, renames or retypes one of its
     * columns would fail the migrate on a real database: Postgres will not drop or retype a column a publication
     * lists, and the CDC step runs after the changelogs, so the column cannot leave the allowlist in the same change.
     */
    private static List<String> changelogKeepsPublishedColumns(Subject s) {
        List<String> found = new ArrayList<>();
        if (s.lock().isEmpty()) {
            return found;
        }
        Lock lock = s.lock().get();
        Set<String> goneTables = new LinkedHashSet<>();
        for (String qualified : lock.columns()) {
            String table = qualified.substring(0, qualified.indexOf('.'));
            String column = qualified.substring(qualified.indexOf('.') + 1);
            Optional<ChangelogSchema.TableShape> shape = s.schema().table(table);
            if (shape.isEmpty()) {
                if (goneTables.add(table)) {
                    found.add(table + " is in allowlist.lock and the changelogs drop or rename it: " + TWO_RELEASES);
                }
            } else if (!shape.get().columns().contains(column)) {
                found.add(qualified + " is in allowlist.lock and the changelogs drop it (or rename it): " + TWO_RELEASES);
            } else {
                String was = lock.types().get(qualified);
                String now = shape.get().types().getOrDefault(column, "");
                if (was != null && !was.equals(now)) {
                    found.add(qualified + " is in allowlist.lock as " + was + " and the changelogs retype it to " + now
                            + ": " + TWO_RELEASES);
                }
            }
        }
        return found;
    }

    private static List<String> lockIsCurrent(Subject s) {
        Lock want = Lock.of(s.allowlist(), s.schema());
        if (s.lock().isEmpty()) {
            return List.of("allowlist.lock is missing: run ./gradlew analyticsAllowlistLock");
        }
        return s.lock().get().equals(want) ? List.of() : List.of(STALE);
    }

    // --- what the rules read ---------------------------------------------------------------

    /**
     * The columns and the hashed columns a version published, as {@code table.column}, and each published column's
     * type as the changelogs wrote it (empty in a lock written before types were recorded: no retype is then seen).
     */
    private record Lock(int version, Set<String> columns, Set<String> hashed, Map<String, String> types) {

        static Lock of(Allowlist allowlist, ChangelogSchema schema) {
            Set<String> columns = new LinkedHashSet<>();
            Set<String> hashed = new LinkedHashSet<>();
            Map<String, String> types = new LinkedHashMap<>();
            allowlist.tables().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                Optional<ChangelogSchema.TableShape> shape = schema.table(e.getKey());
                e.getValue().columns().forEach(c -> {
                    columns.add(e.getKey() + "." + c);
                    shape.map(t -> t.types().get(c)).ifPresent(type -> types.put(e.getKey() + "." + c, type));
                });
                e.getValue().hash().forEach(c -> hashed.add(e.getKey() + "." + c));
            });
            return new Lock(allowlist.version(), columns, hashed, types);
        }

        static Lock parse(String text) {
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
            if (!(loaded instanceof Map<?, ?> map) || !(map.get("version") instanceof Integer version)) {
                throw new IllegalStateException("allowlist.lock has no version: run ./gradlew analyticsAllowlistLock");
            }
            Map<String, String> types = new LinkedHashMap<>();
            if (map.get("types") instanceof Map<?, ?> typed) {
                typed.forEach((column, type) -> types.put(String.valueOf(column), String.valueOf(type)));
            }
            return new Lock(version, names(map.get("columns")), names(map.get("hashed")), types);
        }

        private static Set<String> names(Object list) {
            Set<String> names = new LinkedHashSet<>();
            if (list instanceof List<?> items) {
                items.forEach(i -> names.add(String.valueOf(i)));
            }
            return names;
        }

        String render() {
            StringBuilder out = new StringBuilder("# Written by ./gradlew analyticsAllowlistLock; commit it, never edit it.\n")
                    .append("# What each allowlist version published: a drop, rename or un-hash needs a new version, and a\n")
                    .append("# column listed here is never dropped or retyped by a changelog (two releases: GUIDE section 19).\n")
                    .append("version: ").append(version).append('\n');
            list(out, "columns", columns);
            list(out, "hashed", hashed);
            if (!types.isEmpty()) {
                out.append("types:\n");
                types.forEach((column, type) -> out.append("  ").append(column).append(": '")
                        .append(type.replace("'", "''")).append("'\n"));
            }
            return out.toString();
        }

        private static void list(StringBuilder out, String key, Set<String> items) {
            if (items.isEmpty()) {
                out.append(key).append(": []\n");
                return;
            }
            out.append(key).append(":\n");
            items.forEach(i -> out.append("  - ").append(i).append('\n'));
        }
    }

    private record Subject(Allowlist allowlist, Optional<Lock> lock, ChangelogSchema schema, List<Pattern> identifying) {

        boolean looksIdentifying(String column) {
            String lower = column.toLowerCase(Locale.ROOT);
            return identifying.stream().anyMatch(p -> p.matcher(lower).matches());
        }
    }

    private static Subject subject(Path resources) {
        Allowlist allowlist;
        try (InputStream in = Files.newInputStream(resources.resolve(ALLOWLIST))) {
            allowlist = Allowlist.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Path lock = resources.resolve(LOCK);
        Optional<Lock> parsed = Files.isRegularFile(lock) ? Optional.of(Lock.parse(read(lock))) : Optional.empty();
        return new Subject(allowlist, parsed, ChangelogSchema.read(resources), identifyingPatterns());
    }

    /** One lower case name or {@code *} glob per line of the kit's list; {@code #} starts a comment. */
    private static List<Pattern> identifyingPatterns() {
        try (InputStream in = AnalyticsAllowlistTest.class.getClassLoader()
                .getResourceAsStream("analytics/identifying-columns.txt")) {
            assertThat(in).as("analytics/identifying-columns.txt on the test classpath").isNotNull();
            List<Pattern> patterns = new ArrayList<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String text = line.contains("#") ? line.substring(0, line.indexOf('#')) : line;
                for (String word : text.trim().split("\\s+")) {
                    if (!word.isEmpty()) {
                        patterns.add(Pattern.compile(Pattern.quote(word.toLowerCase(Locale.ROOT))
                                .replace("*", "\\E[a-z0-9_]*\\Q")));
                    }
                }
            }
            return patterns;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // --- building a tree in the test -------------------------------------------------------

    private static String allowlist(int version, String columns, String hash, String reasons) {
        return "version: " + version + "\ntables:\n  appointment:\n    columns: [" + columns + "]\n"
                + (hash.isEmpty() ? "" : "    hash: [" + hash + "]\n")
                + (reasons.isEmpty() ? "" : "    reason-identifying: {" + reasons + "}\n");
    }

    private static String lock(int version, String columns, String hashed) {
        return "version: " + version + "\ncolumns: [" + prefixed(columns) + "]\nhashed: [" + prefixed(hashed) + "]\n";
    }

    /** As {@link #lock(int, String, String)}, with the types of {@code APPOINTMENT}'s columns, for the columns listed. */
    private static String lock(int version, String columns, String hashed, Map<String, String> types) {
        StringBuilder out = new StringBuilder(lock(version, columns, hashed)).append("types:\n");
        Arrays.stream(columns.split(",")).map(String::trim).filter(c -> !c.isEmpty())
                .forEach(c -> out.append("  appointment.").append(c).append(": '").append(types.get(c)).append("'\n"));
        return out.toString();
    }

    private static String prefixed(String csv) {
        return Arrays.stream(csv.split(",")).map(String::trim).filter(c -> !c.isEmpty())
                .map(c -> "appointment." + c).collect(Collectors.joining(", "));
    }

    private static String sql(String body) {
        return "--liquibase formatted sql\n\n--changeset test:1\n" + body + "\n";
    }

    private Path tree(String allowlist, String lock, String createTable) {
        write(tmp, ALLOWLIST, allowlist);
        if (lock != null) {
            write(tmp, LOCK, lock);
        }
        write(tmp, "db/changelog/create-table.sql", sql(createTable));
        write(tmp, "db/changelog/db.changelog-master.yaml",
                "databaseChangeLog:\n  - include:\n      file: db/changelog/create-table.sql\n");
        return tmp;
    }

    private static void write(Path root, String relative, String content) {
        try {
            Path file = root.resolve(relative);
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
