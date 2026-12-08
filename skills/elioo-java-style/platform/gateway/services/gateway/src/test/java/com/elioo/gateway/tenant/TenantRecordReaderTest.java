package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class TenantRecordReaderTest {

    private static byte[] example() throws IOException {
        try (InputStream in = TenantRecordReaderTest.class.getResourceAsStream("/tenancy/tenant-record-example.json")) {
            return in.readAllBytes();
        }
    }

    private static Optional<TenantRecord> read(String key, String json) {
        return TenantRecordReader.read(key, json.getBytes(StandardCharsets.UTF_8));
    }

    private static String record(String id, String status, String modes, String extra) {
        return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"modes\":" + modes + extra + "}";
    }

    @Test
    void readsTheContractShape() throws IOException {
        TenantRecord record = TenantRecordReader.read("acme", example()).orElseThrow();

        assertThat(record.id()).isEqualTo("acme");
        assertThat(record.status()).isEqualTo(TenantStatus.ACTIVE);
        assertThat(record.modes()).containsExactlyInAnyOrder(TenantMode.REALM, TenantMode.ORGANIZATION,
                TenantMode.API_CLIENT);
        assertThat(record.identity().realm()).isEqualTo("t-acme");
        assertThat(record.identity().organizationId()).isEqualTo("org-acme-01");
        assertThat(record.identity().clientIds()).containsExactly("acme-integration", "acme-reports");
        assertThat(record.hosts()).containsExactly("acme.localhost", "portal.acme.example.test");
        assertThat(record.requestsPerSecond()).hasValue(50);
        assertThat(record.updatedAt()).isEqualTo(Instant.parse("2026-12-08T09:30:00Z"));
    }

    @Test
    void keyMustEqualId() throws IOException {
        assertThat(TenantRecordReader.read("beta", example())).isEmpty();
        assertThat(TenantRecordReader.read(null, example())).isEmpty();
    }

    @Test
    void slugPattern() {
        for (String bad : List.of("a", "1acme", "Acme", "a".repeat(32))) {
            assertThat(read(bad, record(bad, "active", "[\"realm\"]", ""))).as(bad).isEmpty();
        }
        for (String good : List.of("ab", "acme-health", "a".repeat(31))) {
            assertThat(read(good, record(good, "active", "[\"realm\"]", ""))).as(good).isPresent();
        }
    }

    @Test
    void unknownStatusRefused() {
        assertThat(read("acme", record("acme", "paused", "[\"realm\"]", ""))).isEmpty();
        assertThat(read("acme", record("acme", "ACTIVE", "[\"realm\"]", ""))).isEmpty();
    }

    @Test
    void unknownModeRefused() {
        assertThat(read("acme", record("acme", "active", "[\"realm\",\"magic\"]", ""))).isEmpty();
        assertThat(read("acme", record("acme", "active", "[\"Realm\"]", ""))).isEmpty();
    }

    @Test
    void unknownFieldsIgnored() {
        String extra = ",\"flavour\":\"mint\",\"placements\":{\"x\":1},\"identity\":{\"realm\":\"r\",\"mood\":1}";
        TenantRecord record = read("acme", record("acme", "active", "[\"realm\"]", extra)).orElseThrow();
        assertThat(record.identity().realm()).isEqualTo("r");
    }

    @Test
    void missingLimitsIsEmpty() {
        TenantRecord record = read("acme", record("acme", "active", "[\"realm\"]", "")).orElseThrow();
        assertThat(record.requestsPerSecond()).isEmpty();
    }

    @Test
    void notOneJsonObjectIsRefused() {
        assertThat(read("acme", "[]")).isEmpty();
        assertThat(read("acme", "not json")).isEmpty();
        assertThat(read("acme", "")).isEmpty();
    }

    @Test
    void hostMustBeALowerCaseDnsName() {
        for (String bad : List.of("Acme.localhost", "acme.localhost:8080", "-a.test", "a b.test", "")) {
            String extra = ",\"hosts\":[\"" + bad + "\"]";
            assertThat(read("acme", record("acme", "active", "[\"realm\"]", extra))).as(bad).isEmpty();
        }
    }
}
