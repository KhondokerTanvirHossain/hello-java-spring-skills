package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The record on the wire is the audit service's contract: same fields, same names, nulls included. */
class ActivityRecordContractTest {

    private final JsonMapper json = JsonMapper.builder().build();

    private JsonNode fixture() throws IOException {
        return fixture("/activity/activity-record-v1.json");
    }

    private JsonNode fixture(String resource) throws IOException {
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            return json.readTree(in);
        }
    }

    @Test
    void fixedRecordSerialisesToTheContract() throws IOException {
        ActivityRecord record = new ActivityRecord(Instant.parse("2026-12-06T09:15:30.123Z"),
                "8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f", "GET", "/api/v2/appointment/patient/bookings/{id}", 200, 42,
                "4bf92f3577b34da6a3ce929d0e0e4736", "203.0.113.7", "elioo-patient/3.8.1", "iOS 18.2",
                "gateway-7c9f5b6d44-x2k8m", null);

        JsonNode written = json.readTree(json.writeValueAsString(record));

        assertThat(written).isEqualTo(fixture());
        assertThat(List.copyOf(written.propertyNames())).isEqualTo(List.copyOf(fixture().propertyNames()));
    }

    @Test
    void absentValuesAreWrittenAsNull() {
        ActivityRecord record = new ActivityRecord(Instant.EPOCH, null, "GET", "/", 404, 1, "t", null, null, null, "g", null);

        JsonNode written = json.readTree(json.writeValueAsString(record));

        assertThat(written.has("userId")).isTrue();
        assertThat(written.get("userId").isNull()).isTrue();
        assertThat(written.get("appVersion").isNull()).isTrue();
        assertThat(written.get("platform").isNull()).isTrue();
        assertThat(written.has("key")).isFalse();
    }

    @Test
    void recordWithTenantMatchesTenantExample() throws IOException {
        ActivityRecord record = new ActivityRecord(Instant.parse("2026-12-06T09:15:30.123Z"),
                "8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f", "GET", "/api/v2/appointment/patient/bookings/{id}", 200, 42,
                "4bf92f3577b34da6a3ce929d0e0e4736", "203.0.113.7", "elioo-patient/3.8.1", "iOS 18.2",
                "gateway-7c9f5b6d44-x2k8m", "acme");

        JsonNode written = json.readTree(json.writeValueAsString(record));
        JsonNode expected = fixture("/activity/activity-record-v1-tenant.json");

        assertThat(written).isEqualTo(expected);
        assertThat(List.copyOf(written.propertyNames())).isEqualTo(List.copyOf(expected.propertyNames()));
    }

    @Test
    void recordWithoutTenantLeavesTenantIdOut() {
        ActivityRecord record = new ActivityRecord(Instant.EPOCH, null, "GET", "/", 404, 1, "t", null, null, null, "g", null);

        assertThat(json.writeValueAsString(record)).doesNotContain("tenantId");
    }
}
