package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** A tenant record as {@code platform.tenant.v1} carries it (P51, R17): read as the contract's example, never by value in a message. */
@DisplayName("TenantRecord")
class TenantRecordTest {

    private static final JsonMapper JSON = new JsonMapper();

    @Test
    @DisplayName("reads the active example")
    void readsTheActiveExample() {
        TenantRecord record = TenantRecord.read(JSON, example("tenant-active"));

        assertThat(record.id()).isEqualTo("alpha");
        assertThat(record.status()).isEqualTo(TenantStatus.ACTIVE);
        assertThat(record.modes()).containsExactlyInAnyOrder(TenantMode.REALM, TenantMode.API_CLIENT);
        assertThat(record.identity().realm()).isEqualTo("alpha");
        assertThat(record.identity().organizationId()).isNull();
        assertThat(record.identity().clientIds()).containsExactly("alpha-integration");
        assertThat(record.hosts()).containsExactly("alpha.example.test");
        assertThat(record.placementFor("appointment")).contains(new TenantRecord.Placement("main", "t_alpha"));
        assertThat(record.placementFor("billing")).isEmpty();
        assertThat(record.plan()).isEqualTo("standard");
        assertThat(record.offboarding()).isEqualTo(new TenantRecord.Offboarding(true, 30, 90, "P7Y"));
        assertThat(record.limits()).isEqualTo(new TenantRecord.Limits(50));
        assertThat(record.updatedAt()).isEqualTo(Instant.parse("2026-12-08T09:30:00Z"));
    }

    @Test
    @DisplayName("reads the removed example, whose realm is null and whose organization is set")
    void readsTheRemovedExample() {
        TenantRecord record = TenantRecord.read(JSON, example("tenant-removed"));

        assertThat(record.status()).isEqualTo(TenantStatus.REMOVED);
        assertThat(record.modes()).isEqualTo(Set.of(TenantMode.ORGANIZATION));
        assertThat(record.identity().realm()).isNull();
        assertThat(record.identity().organizationId()).isEqualTo("5b1d3c0e-8a52-4d0e-9a47-0c0f1d6c2a11");
    }

    @Test
    @DisplayName("a field this version does not know is ignored")
    void ignoresUnknownField() {
        String json = example("tenant-active").replaceFirst("\\{", "{\"colour\": \"blue\", \"nested\": {\"a\": [1, 2]},");

        assertThat(TenantRecord.read(JSON, json).id()).isEqualTo("alpha");
    }

    @Test
    @DisplayName("a status outside the five is an invalid record that names status and not the value")
    void badStatusIsInvalidRecord() {
        String json = example("tenant-active").replace("\"active\"", "\"hibernating\"");

        assertThatThrownBy(() -> TenantRecord.read(JSON, json))
                .isInstanceOf(InvalidTenantRecordException.class)
                .hasMessageContaining("status")
                .hasMessageNotContaining("hibernating");
    }

    @Test
    @DisplayName("a mode outside the three is an invalid record that names modes and not the value")
    void badModeIsInvalidRecord() {
        String json = example("tenant-active").replace("\"api-client\"", "\"telepathy\"");

        assertThatThrownBy(() -> TenantRecord.read(JSON, json))
                .isInstanceOf(InvalidTenantRecordException.class)
                .hasMessageContaining("modes")
                .hasMessageNotContaining("telepathy");
    }

    @Test
    @DisplayName("a record without an id, or not JSON at all, is invalid and echoes none of its text")
    void missingIdAndGarbageAreInvalid() {
        assertThatThrownBy(() -> TenantRecord.read(JSON, example("tenant-active").replace("\"id\": \"alpha\",", "")))
                .isInstanceOf(InvalidTenantRecordException.class)
                .hasMessageContaining("id");
        assertThatThrownBy(() -> TenantRecord.read(JSON, "secret-garbage {"))
                .isInstanceOf(InvalidTenantRecordException.class)
                .hasMessageNotContaining("secret-garbage");
    }

    @Test
    @DisplayName("a timestamp that is not a date-time is invalid, naming updatedAt and not the value")
    void badUpdatedAtIsInvalidRecord() {
        String json = example("tenant-active").replace("2026-12-08T09:30:00Z", "last-tuesday");

        assertThatThrownBy(() -> TenantRecord.read(JSON, json))
                .isInstanceOf(InvalidTenantRecordException.class)
                .hasMessageContaining("updatedAt")
                .hasMessageNotContaining("last-tuesday");
    }

    @Test
    @DisplayName("TenantMode.of maps the three claim values and refuses any other without echoing it")
    void modeOfClaim() {
        assertThat(TenantMode.of("realm")).isEqualTo(TenantMode.REALM);
        assertThat(TenantMode.of("organization")).isEqualTo(TenantMode.ORGANIZATION);
        assertThat(TenantMode.of("api-client")).isEqualTo(TenantMode.API_CLIENT);
        assertThatThrownBy(() -> TenantMode.of("telepathy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("telepathy");
    }

    static String example(String name) {
        try (InputStream in = TenantRecordTest.class.getResourceAsStream("/tenancy/examples/" + name + ".json")) {
            assertThat(in).as(name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
