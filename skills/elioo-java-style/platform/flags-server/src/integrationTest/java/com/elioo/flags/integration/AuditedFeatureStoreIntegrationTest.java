package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.springjdbc.store.FeatureStoreSpringJdbc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.audit.Actor;
import com.elioo.flags.store.AuditedFeatureStore;
import com.elioo.flags.store.RegisteredFlags;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The audited feature store (§5.5a, §5.7) against a real Postgres: one row per change, in the
 * change's own transaction, with the actor, the state before and after, and the request's trace id.
 * Features are set up through the raw store, so a test sees only the rows of the call it makes.
 */
@DisplayName("Audited feature store")
class AuditedFeatureStoreIntegrationTest extends AbstractFlagsServerTest {

    private static final String CONSOLE = "/ff4j-console/";

    @Autowired
    private FeatureStore featureStore;
    @Autowired
    private FeatureStoreSpringJdbc rawStore;
    @Autowired
    private RegisteredFlags registered;
    @Autowired
    private JsonMapper json;

    private final List<String> uids = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        ownerJdbc().sql("ALTER TABLE flags.audit_event DROP CONSTRAINT IF EXISTS audit_event_forced_failure_chk").update();
        for (String uid : uids) {
            if (rawStore.exist(uid)) {
                rawStore.delete(uid);
            }
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", uid).update();
            ownerJdbc().sql("DELETE FROM flags.flag_registration WHERE uid = :t").param("t", uid).update();
        }
        for (String group : groups) {
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", group).update();
        }
    }

    @Test
    @DisplayName("a console toggle writes before and after with the signed-in user and a trace id")
    void consoleToggleWritesBeforeAndAfterWithTheUser() {
        String uid = rawFeature(true, "console-group");
        ConsoleSession session = signInAsAdmin();

        assertThat(session.get(CONSOLE + "features?op=disable&uid=" + uid).statusCode()).isLessThan(400);

        List<Map<String, Object>> rows = rows(uid);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row).containsEntry("actor", ADMIN_USERNAME).containsEntry("actor_type", "USER")
                .containsEntry("action", "DISABLE").containsEntry("target_type", "FEATURE");
        assertThat(tree(row, "before").get("enable").asBoolean()).isTrue();
        assertThat(tree(row, "after").get("enable").asBoolean()).isFalse();
        assertThat((String) row.get("trace_id")).isNotBlank();
        assertThat(rawStore.read(uid).isEnable()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"CREATE", "UPDATE", "DELETE", "ENABLE", "DISABLE", "GRANT_ROLE", "REMOVE_ROLE",
            "ADD_TO_GROUP", "REMOVE_FROM_GROUP"})
    @DisplayName("every mutation writes exactly one row with its action")
    void everyMutationWritesOneRow(String action) {
        String uid = uid();
        if (!action.equals("CREATE")) {
            rawStore.create(new Feature(uid, true, "d", uniqueGroup(), Set.of("ROLE_A")));
        }
        switch (action) {
            case "CREATE" -> featureStore.create(new Feature(uid, true, "d", uniqueGroup(), Set.of()));
            case "UPDATE" -> featureStore.update(new Feature(uid, false, "changed", uniqueGroup(), Set.of("ROLE_A")));
            case "DELETE" -> featureStore.delete(uid);
            case "ENABLE" -> featureStore.enable(uid);
            case "DISABLE" -> featureStore.disable(uid);
            case "GRANT_ROLE" -> featureStore.grantRoleOnFeature(uid, "ROLE_B");
            case "REMOVE_ROLE" -> featureStore.removeRoleFromFeature(uid, "ROLE_A");
            case "ADD_TO_GROUP" -> featureStore.addToGroup(uid, uniqueGroup());
            case "REMOVE_FROM_GROUP" -> featureStore.removeFromGroup(uid, rawStore.read(uid).getGroup());
            default -> throw new IllegalArgumentException(action);
        }

        List<Map<String, Object>> rows = rows(uid);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("action", action).containsEntry("actor", "system")
                .containsEntry("actor_type", "SYSTEM");
    }

    @Test
    @DisplayName("a change that fails writes no row")
    void aFailedChangeWritesNoRow() {
        String uid = uid();

        assertThatThrownBy(() -> featureStore.delete(uid)).isInstanceOf(RuntimeException.class);

        assertThat(rows(uid)).isEmpty();
    }

    @Test
    @DisplayName("when the audit insert fails, the change is rolled back")
    void aFailedAuditWriteRollsBackTheChange() {
        String uid = rawFeature(true, uniqueGroup());
        ownerJdbc().sql("ALTER TABLE flags.audit_event ADD CONSTRAINT audit_event_forced_failure_chk CHECK (target <> '"
                + uid + "')").update();

        assertThatThrownBy(() -> featureStore.disable(uid)).isInstanceOf(RuntimeException.class);

        assertThat(rawStore.read(uid).isEnable()).as("the feature stays as it was").isTrue();
        assertThat(rows(uid)).isEmpty();
    }

    @Test
    @DisplayName("a group switch is audited per feature, plus one group row")
    void groupDisableIsAuditedPerFeature() {
        String group = uniqueGroup();
        List<String> members = List.of(rawFeature(true, group), rawFeature(true, group), rawFeature(true, group));

        featureStore.disableGroup(group);

        for (String uid : members) {
            assertThat(rows(uid)).hasSize(1).first().satisfies(row -> assertThat(row).containsEntry("action", "DISABLE"));
            assertThat(rawStore.read(uid).isEnable()).isFalse();
        }
        List<Map<String, Object>> groupRows = rows(group);
        assertThat(groupRows).hasSize(1);
        assertThat(groupRows.get(0)).containsEntry("action", "GROUP_DISABLE").containsEntry("target_type", "GROUP");
        assertThat(tree(groupRows.get(0), "after").get("changed")).hasSize(3);
        assertThat(tree(groupRows.get(0), "after").get("skippedUnreleased")).isEmpty();
    }

    @Test
    @DisplayName("enabling a group leaves its unreleased routes off and says so")
    void groupEnableSkipsUnreleasedRoutes() {
        String group = uniqueGroup();
        String held = rawFeature(false, group);
        String other = rawFeature(false, group);
        registered.touch(held, RegisteredFlags.Kind.ROUTE, group, false, Instant.now());

        featureStore.enableGroup(group);

        assertThat(rawStore.read(held).isEnable()).isFalse();
        assertThat(rawStore.read(other).isEnable()).isTrue();
        assertThat(rows(held)).isEmpty();
        Map<String, Object> groupRow = rows(group).get(0);
        assertThat(groupRow).containsEntry("action", "GROUP_ENABLE");
        assertThat(tree(groupRow, "after").get("skippedUnreleased").get(0).asString()).isEqualTo(held);
        assertThat(tree(groupRow, "after").get("changed").get(0).asString()).isEqualTo(other);
    }

    /**
     * ff4j's console runs {@code createSchema} and {@code clearCache} only on a POST to {@code home} (its GET ignores
     * {@code op}), as its Administration dialogs send them: same origin, no CSRF token. The POST's {@code createSchema}
     * reaches the store's refusal, which ff4j shows as its message; {@code clearCache} finds no cache (this server has
     * none) and touches no store.
     */
    @Test
    @DisplayName("clear and createSchema are refused, in the store and in the console's own POST, and change nothing")
    void clearAndCreateSchemaAreRefused() {
        rawFeature(true, uniqueGroup());
        // Signed in first: the sign-in and the admin's password change write audit rows of their own.
        ConsoleSession session = signInAsAdmin();
        Map<String, Long> before = counts();

        assertThatThrownBy(featureStore::clear).isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("clear is not available on this server");
        assertThatThrownBy(featureStore::createSchema).isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("createSchema is not available on this server");
        Map<String, String> shown = Map.of(
                "createSchema", "Cannot create Schema:createSchema is not available on this server",
                "clearCache", "Cache not present: it cannot be cleared!");
        shown.forEach((op, message) -> {
            HttpResponse<String> answer = session.postFormWithoutCsrf(CONSOLE + "home", Map.of("op", op),
                    Map.of("Origin", baseUrl()));
            assertThat(answer.statusCode()).as(op).isEqualTo(200);
            assertThat(answer.body()).as(op).contains(message)
                    .doesNotContain("UnsupportedOperationException", "java.lang.", "\tat ");
        });

        assertThat(counts()).isEqualTo(before);
    }

    /**
     * The console's Import is not offered ({@code views/view-home.html}), and a hand-made one imports nothing: ff4j's
     * servlet is registered without a multipart config, so ff4j cannot read the file. ff4j's page then fails while it
     * renders, so the answer may be a 500 or cut short; what is checked is that nothing was written.
     */
    @Test
    @DisplayName("a hand-made console import of a feature file creates nothing and writes no row")
    void consoleImportImportsNothing() {
        String imported = uid();
        ConsoleSession session = signInAsAdmin();
        Map<String, Long> before = counts();

        try {
            session.postFileWithoutCsrf(CONSOLE + "home", Map.of("op", "import"), "flipFile", "features.yml",
                    "ff4j:\n  features:\n    - uid: " + imported + "\n      enable: true\n",
                    Map.of("Origin", baseUrl()));
        } catch (IllegalStateException ignored) {
            // ff4j's page broke off mid-answer: the answer is not what this test is about.
        }

        assertThat(rawStore.exist(imported)).isFalse();
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    @DisplayName("an import creates the new feature and updates the existing one, one row each")
    void importWritesOneRowPerItem() {
        String existing = rawFeature(true, uniqueGroup());
        String created = uid();

        featureStore.importFeatures(List.of(new Feature(existing, false, "changed", uniqueGroup(), Set.of()),
                new Feature(created, true, "d", uniqueGroup(), Set.of())));

        assertThat(rows(existing)).hasSize(1).first().satisfies(row -> assertThat(row).containsEntry("action", "UPDATE"));
        assertThat(rows(created)).hasSize(1).first().satisfies(row -> assertThat(row).containsEntry("action", "CREATE"));
        assertThat(rawStore.read(existing).isEnable()).isFalse();
        assertThat(rawStore.exist(created)).isTrue();
    }

    @Test
    @DisplayName("reads write no row")
    void readsWriteNoRows() {
        String uid = rawFeature(true, uniqueGroup());
        String group = rawStore.read(uid).getGroup();
        long before = auditRows();

        featureStore.exist(uid);
        featureStore.read(uid);
        featureStore.readAll();
        featureStore.existGroup(group);
        featureStore.readGroup(group);
        featureStore.readAllGroups();

        assertThat(auditRows()).isEqualTo(before);
    }

    @Test
    @DisplayName("an actor bound by a registration wins")
    void boundActorWins() throws Exception {
        String uid = uid();

        ScopedValue.where(Actor.BOUND, Actor.registration("meds"))
                .run(() -> featureStore.create(new Feature(uid, false, "d", uniqueGroup(), Set.of())));

        assertThat(rows(uid)).hasSize(1).first().satisfies(row -> assertThat(row)
                .containsEntry("actor", "registration:meds").containsEntry("actor_type", "REGISTRATION"));
    }

    @Test
    @DisplayName("the console's home names the audited store and its picture is served")
    void theConsoleHomeShowsTheStoreBadges() {
        assertThat(featureStore).isInstanceOf(AuditedFeatureStore.class);
        ConsoleSession session = signInAsAdmin();

        String home = session.get(CONSOLE).body();

        for (String picture : List.of("db-audited.png", "db-inmemory.png")) {
            assertThat(home).contains("static/img/db/" + picture);
        }
        HttpResponse<byte[]> audited = session.getBytes(CONSOLE + "static/img/db/db-audited.png");
        assertThat(audited.statusCode()).isEqualTo(200);
        assertThat(audited.headers().firstValue("Content-Type").orElse("")).startsWith("image/");
        assertThat(audited.body()).as("a real picture, not an error text").hasSizeGreaterThan(500);
    }

    private String uid() {
        String uid = "t3-" + UUID.randomUUID();
        uids.add(uid);
        return uid;
    }

    private String uniqueGroup() {
        String group = "g3-" + UUID.randomUUID();
        groups.add(group);
        return group;
    }

    private String rawFeature(boolean enable, String group) {
        String uid = uid();
        if (!groups.contains(group)) {
            groups.add(group);
        }
        rawStore.create(new Feature(uid, enable, "d", group, Set.of()));
        return uid;
    }

    private List<Map<String, Object>> rows(String target) {
        return ownerJdbc().sql("""
                SELECT actor, actor_type, action, target_type, target, before::text AS before, after::text AS after, trace_id
                FROM flags.audit_event WHERE target = :t ORDER BY at, id
                """).param("t", target).query().listOfRows();
    }

    private JsonNode tree(Map<String, Object> row, String column) {
        return json.readTree((String) row.get(column));
    }

    private long auditRows() {
        return ownerJdbc().sql("SELECT count(*) FROM flags.audit_event").query(Long.class).single();
    }

    private Map<String, Long> counts() {
        Map<String, Long> counts = new java.util.LinkedHashMap<>();
        for (String table : List.of("ff4j_features", "ff4j_roles", "ff4j_custom_properties", "ff4j_properties",
                "audit_event", "console_user", "flag_registration")) {
            counts.put(table, ownerJdbc().sql("SELECT count(*) FROM flags." + table).query(Long.class).single());
        }
        return counts;
    }
}
