package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.ff4j.FF4j;
import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.property.Property;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.PropertyStore;
import org.ff4j.strategy.WhiteListStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The schema Liquibase owns (§5.6): ff4j's four tables and the server's three, ff4j's Spring-JDBC
 * stores working on them through Spring 7 and Postgres, and the runtime user held to its grants.
 */
@DisplayName("Schema and stores")
class SchemaIntegrationTest extends AbstractFlagsServerTest {

    private static final String FEATURE_UID = "schema-test.feature";
    private static final String PROPERTY_NAME = "meds.x";

    @Autowired
    private FeatureStore featureStore;

    @Autowired
    private PropertyStore propertyStore;

    @Autowired
    private FF4j ff4j;

    private UUID auditRowId;

    @AfterEach
    void removeWhatTheTestWrote() {
        ownerJdbc().sql("DELETE FROM flags.ff4j_roles WHERE feat_uid = :uid").param("uid", FEATURE_UID).update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_custom_properties WHERE feat_uid = :uid").param("uid", FEATURE_UID).update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_features WHERE feat_uid = :uid").param("uid", FEATURE_UID).update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_properties WHERE property_id = :name").param("name", PROPERTY_NAME).update();
        if (auditRowId != null) {
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE id = :id").param("id", auditRowId).update();
        }
    }

    @Test
    @DisplayName("Liquibase creates ff4j's four tables and the server's three, and never FF4J_AUDIT")
    void liquibaseCreatesTheFf4jAndServerTables() {
        List<String> tables = ownerJdbc().sql("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'flags' AND table_name NOT LIKE 'databasechangelog%'
                """)
                .query(String.class)
                .list();

        assertThat(tables).containsExactlyInAnyOrder("ff4j_features", "ff4j_roles", "ff4j_custom_properties",
                        "ff4j_properties", "console_user", "audit_event", "flag_registration")
                .doesNotContain("ff4j_audit");
    }

    @Test
    @DisplayName("ff4j's Spring-JDBC stores write and read a feature and a property back unchanged")
    void springJdbcStoresRoundTrip() {
        Feature feature = new Feature(FEATURE_UID, true, "a feature with a rule", "meds", Set.of("DOCTOR"),
                new WhiteListStrategy("u1"));
        PropertyString property = new PropertyString(PROPERTY_NAME, "a", Set.of("a", "b"));

        featureStore.create(feature);
        propertyStore.createProperty(property);

        Feature read = featureStore.read(FEATURE_UID);
        assertThat(read).usingRecursiveComparison().isEqualTo(feature);
        assertThat(read.getFlippingStrategy()).isInstanceOf(WhiteListStrategy.class);
        assertThat(read.getFlippingStrategy().getInitParams()).containsEntry("grantedClients", "u1");
        Property<?> readProperty = propertyStore.readProperty(PROPERTY_NAME);
        assertThat(readProperty).isInstanceOf(PropertyString.class)
                .usingRecursiveComparison().isEqualTo(property);
    }

    @Test
    @DisplayName("the runtime user may insert and read audit rows, never update or delete one")
    void runtimeUserCannotUpdateOrDeleteAuditRows() {
        auditRowId = UUID.randomUUID();

        appJdbc().sql("""
                INSERT INTO flags.audit_event (id, at, actor, actor_type, action, target_type, target)
                VALUES (:id, :at, 'system', 'SYSTEM', 'TEST', 'FEATURE', :target)
                """)
                .param("id", auditRowId)
                .param("at", Timestamp.from(Instant.now()))
                .param("target", FEATURE_UID)
                .update();
        Long rows = appJdbc().sql("SELECT count(*) FROM flags.audit_event WHERE id = :id")
                .param("id", auditRowId)
                .query(Long.class)
                .single();

        assertThat(rows).isEqualTo(1L);
        assertThatThrownBy(() -> appJdbc().sql("UPDATE flags.audit_event SET actor = 'someone' WHERE id = :id")
                .param("id", auditRowId)
                .update())
                .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("42501"));
        assertThatThrownBy(() -> appJdbc().sql("DELETE FROM flags.audit_event WHERE id = :id")
                .param("id", auditRowId)
                .update())
                .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("42501"));
    }

    @Test
    @DisplayName("the runtime user cannot change the schema")
    void runtimeUserCannotChangeTheSchema() {
        assertThatThrownBy(() -> appJdbc().sql("CREATE TABLE flags.x (id int)").update())
                .satisfies(failure -> assertThat(sqlState(failure)).isEqualTo("42501"));
    }

    @Test
    @DisplayName("ff4j's own event audit is off: the server never evaluates a flag")
    void ff4jEventAuditIsOff() {
        assertThat(ff4j.isEnableAudit()).isFalse();
    }
}
