package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.ff4j.property.PropertyString;
import org.ff4j.property.store.PropertyStore;
import org.ff4j.springjdbc.store.PropertyStoreSpringJdbc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The audited property store (§5.7): one row per change, with the value before and after. */
@DisplayName("Audited property store")
class AuditedPropertyStoreIntegrationTest extends AbstractFlagsServerTest {

    @Autowired
    private PropertyStore propertyStore;
    @Autowired
    private PropertyStoreSpringJdbc rawStore;
    @Autowired
    private JsonMapper json;

    private final List<String> names = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String name : names) {
            if (rawStore.existProperty(name)) {
                rawStore.deleteProperty(name);
            }
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", name).update();
        }
    }

    @Test
    @DisplayName("a value change writes the value before and after")
    void valueChangeWritesBeforeAndAfter() {
        String name = name();
        rawStore.createProperty(new PropertyString(name, "old"));

        propertyStore.updateProperty(name, "new");

        List<Map<String, Object>> rows = rows(name);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("action", "UPDATE").containsEntry("target_type", "PROPERTY");
        assertThat(tree(rows.get(0), "before").get("value").asString()).isEqualTo("old");
        assertThat(tree(rows.get(0), "after").get("value").asString()).isEqualTo("new");
    }

    @Test
    @DisplayName("a create and a delete are each audited")
    void createAndDeleteAudited() {
        String name = name();

        propertyStore.createProperty(new PropertyString(name, "v"));
        propertyStore.deleteProperty(name);

        List<Map<String, Object>> rows = rows(name);
        assertThat(rows).extracting(row -> row.get("action")).containsExactly("CREATE", "DELETE");
        assertThat(rows.get(0).get("before")).isNull();
        assertThat(tree(rows.get(0), "after").get("name").asString()).isEqualTo(name);
        assertThat(rows.get(1).get("after")).isNull();
    }

    @Test
    @DisplayName("an import creates the new property and updates the existing one, one row each")
    void importWritesOneRowPerItem() {
        String existing = name();
        String created = name();
        rawStore.createProperty(new PropertyString(existing, "old"));

        propertyStore.importProperties(List.of(new PropertyString(existing, "new"), new PropertyString(created, "v")));

        assertThat(rows(existing)).hasSize(1);
        assertThat(rows(existing).get(0)).containsEntry("action", "UPDATE");
        assertThat(rows(created)).hasSize(1);
        assertThat(rows(created).get(0)).containsEntry("action", "CREATE");
        assertThat(rawStore.readProperty(existing).asString()).isEqualTo("new");
    }

    @Test
    @DisplayName("a failed change writes no row")
    void aFailedChangeWritesNoRow() {
        String name = name();

        assertThatThrownBy(() -> propertyStore.deleteProperty(name)).isInstanceOf(RuntimeException.class);

        assertThat(rows(name)).isEmpty();
    }

    @Test
    @DisplayName("clear and createSchema are refused and nothing changes")
    void clearRefused() {
        String name = name();
        rawStore.createProperty(new PropertyString(name, "v"));
        long before = ownerJdbc().sql("SELECT count(*) FROM flags.ff4j_properties").query(Long.class).single();

        assertThatThrownBy(propertyStore::clear).isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("clear is not available on this server");
        assertThatThrownBy(propertyStore::createSchema).isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("createSchema is not available on this server");

        assertThat(ownerJdbc().sql("SELECT count(*) FROM flags.ff4j_properties").query(Long.class).single())
                .isEqualTo(before);
        assertThat(rows(name)).isEmpty();
    }

    @Test
    @DisplayName("reads write no row")
    void readsWriteNoRows() {
        String name = name();
        rawStore.createProperty(new PropertyString(name, "v"));

        propertyStore.existProperty(name);
        propertyStore.readProperty(name);
        propertyStore.readAllProperties();
        propertyStore.listPropertyNames();

        assertThat(rows(name)).isEmpty();
    }

    private String name() {
        String name = "t3-prop-" + UUID.randomUUID();
        names.add(name);
        return name;
    }

    private List<Map<String, Object>> rows(String target) {
        return ownerJdbc().sql("""
                SELECT action, target_type, before::text AS before, after::text AS after
                FROM flags.audit_event WHERE target = :t ORDER BY at, id
                """).param("t", target).query().listOfRows();
    }

    private JsonNode tree(Map<String, Object> row, String column) {
        return json.readTree((String) row.get(column));
    }
}
