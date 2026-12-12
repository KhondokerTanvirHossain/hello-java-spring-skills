package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The activity ingest's reading rules (GUIDE §17) over the gateway's contract example. */
@DisplayName("ActivityRecordReader")
class ActivityRecordReaderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ActivityRecordReader reader = new ActivityRecordReader();

    @Test
    @DisplayName("it reads the contract example, every field")
    void readsContractExample() {
        ActivityRecordReader.Reading reading = reader.read(bytes(example()));

        ActivityRecord record = reading.record();
        assertThat(record.time()).isEqualTo(Instant.parse("2026-12-06T09:15:30.123Z"));
        assertThat(record.userId()).isEqualTo("8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f");
        assertThat(record.method()).isEqualTo("GET");
        assertThat(record.route()).isEqualTo("/api/v2/appointment/patient/bookings/{id}");
        assertThat(record.status()).isEqualTo(200);
        assertThat(record.durationMs()).isEqualTo(42);
        assertThat(record.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(record.clientIp()).isEqualTo("203.0.113.7");
        assertThat(record.appVersion()).isEqualTo("elioo-patient/3.8.1");
        assertThat(record.platform()).isEqualTo("iOS 18.2");
        assertThat(record.gatewayInstance()).isEqualTo("gateway-7c9f5b6d44-x2k8m");
        assertThat(reading.routeSanitised()).isFalse();
    }

    @Test
    @DisplayName("a record that carries a tenant is accepted; its tenant comes from the header")
    void tenantRecordIsAccepted() throws IOException {
        ObjectNode event;
        try (InputStream in = ActivityRecordReaderTest.class.getResourceAsStream("/contract/activity-record-v1-tenant.json")) {
            event = (ObjectNode) JSON.readTree(in);
        }

        ActivityRecord record = reader.read(bytes(event)).record();

        assertThat(event.get("tenantId").asText()).isEqualTo("acme");
        assertThat(record.userId()).isEqualTo("8d2c4e6f-1a3b-7c5d-9e7f-0a1b2c3d4e5f");
        assertThat(record.method()).isEqualTo("GET");
    }

    @Test
    @DisplayName("a public route's record has no user, and the optional fields may be absent or null")
    void optionalFieldsMayBeAbsent() {
        ObjectNode event = example();
        event.remove("userId");
        event.putNull("traceId");
        event.remove("appVersion");
        event.remove("platform");
        event.remove("gatewayInstance");
        event.remove("clientIp");

        ActivityRecord record = reader.read(bytes(event)).record();

        assertThat(record.userId()).isNull();
        assertThat(record.traceId()).isNull();
        assertThat(record.clientIp()).isNull();
        assertThat(record.appVersion()).isNull();
    }

    @Test
    @DisplayName("unknown fields are ignored, so a newer gateway's record still reads")
    void unknownFieldIgnored() {
        ObjectNode event = example();
        event.put("somethingNew", true);

        assertThat(reader.read(bytes(event)).record().method()).isEqualTo("GET");
    }

    @Test
    @DisplayName("a route with a query and a raw id is stored masked, and the reading says so")
    void routeSanitised() {
        ObjectNode event = example();
        event.put("route", "/api/v2/bookings/3f9c2d1e-84b7-7c55-a0e3-6b1d9f4a7c28?q=1");

        ActivityRecordReader.Reading reading = reader.read(bytes(event));

        assertThat(reading.record().route()).isEqualTo("/api/v2/bookings/{id}");
        assertThat(reading.routeSanitised()).isTrue();
    }

    @Test
    @DisplayName("a client address that is not an IP literal is stored as null, not refused")
    void badClientIpStoredAsNull() {
        for (String ip : new String[] {"not-an-ip", "999.1.1.1", "1.2.3", "", "example.com", "10.0.0.1/8",
            "fe80::1%eth0", "::g", "1.2.3.4 "}) {
            ObjectNode event = example();
            event.put("clientIp", ip);

            assertThat(reader.read(bytes(event)).record().clientIp()).as("clientIp %s", ip).isNull();
        }
    }

    @Test
    @DisplayName("an IPv6 address is stored in a form Postgres reads, an IPv4-mapped one as IPv4")
    void ipv6Normalised() {
        ObjectNode event = example();
        event.put("clientIp", "2001:db8::1");
        assertThat(reader.read(bytes(event)).record().clientIp()).isEqualTo("2001:db8:0:0:0:0:0:1");

        event.put("clientIp", "::ffff:203.0.113.7");
        assertThat(reader.read(bytes(event)).record().clientIp()).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("a record with no time is refused, naming the field")
    void missingTimeRefused() {
        ObjectNode event = example();
        event.remove("time");

        assertThatThrownBy(() -> reader.read(bytes(event)))
                .isInstanceOf(InvalidActivityRecordException.class)
                .hasMessageContaining("time");
    }

    @Test
    @DisplayName("a record with no method or no route is refused, and so is one with a blank one")
    void missingMethodOrRouteRefused() {
        for (String field : new String[] {"method", "route"}) {
            ObjectNode absent = example();
            absent.remove(field);
            assertThatThrownBy(() -> reader.read(bytes(absent))).isInstanceOf(InvalidActivityRecordException.class)
                    .hasMessageContaining(field);
            ObjectNode blank = example();
            blank.put(field, "  ");
            assertThatThrownBy(() -> reader.read(bytes(blank))).isInstanceOf(InvalidActivityRecordException.class)
                    .hasMessageContaining(field);
        }
    }

    @Test
    @DisplayName("a missing status or duration is refused: the columns are not null")
    void missingStatusOrDurationRefused() {
        for (String field : new String[] {"status", "durationMs"}) {
            ObjectNode event = example();
            event.remove(field);
            assertThatThrownBy(() -> reader.read(bytes(event))).isInstanceOf(InvalidActivityRecordException.class)
                    .hasMessageContaining(field);
        }
    }

    @Test
    @DisplayName("values the columns could not hold are refused: bad time, status out of range, negative or fractional numbers")
    void unstorableValuesRefused() {
        assertRefused("time", "yesterday");
        assertRefused("time", "1969-12-31T23:59:59Z");
        assertRefused("time", "+10000-01-01T00:00:00Z");
        assertRefused("status", 99);
        assertRefused("status", 600);
        assertRefused("status", 200.5);
        assertRefused("status", "200");
        assertRefused("durationMs", -1);
        assertRefused("durationMs", 3_000_000_000L);
        assertRefused("durationMs", 1.5);
        assertRefused("method", 7);
        assertRefused("route", false);
    }

    @Test
    @DisplayName("an over-long string is refused, at the bound and not before")
    void overLongStringsRefused() {
        assertAccepted("method", "x".repeat(16));
        assertRefused("method", "x".repeat(17));
        assertAccepted("route", "/" + "x".repeat(2047));
        assertRefused("route", "/" + "x".repeat(2048));
        assertAccepted("userId", "x".repeat(128));
        assertRefused("userId", "x".repeat(129));
        assertAccepted("traceId", "x".repeat(128));
        assertRefused("traceId", "x".repeat(129));
        assertAccepted("appVersion", "x".repeat(128));
        assertRefused("appVersion", "x".repeat(129));
        assertAccepted("platform", "x".repeat(128));
        assertRefused("platform", "x".repeat(129));
        assertAccepted("gatewayInstance", "x".repeat(128));
        assertRefused("gatewayInstance", "x".repeat(129));
    }

    @Test
    @DisplayName("a string with a NUL character is refused: Postgres text cannot hold one")
    void nulRefused() {
        assertRefused("userId", "a\u0000b");
        assertRefused("route", "/a\u0000b");
    }

    @Test
    @DisplayName("a route's bound counts the route as it is stored, so a long query string alone is no reason to refuse")
    void routeBoundAfterSanitising() {
        ObjectNode event = example();
        event.put("route", "/x?" + "q".repeat(5000));

        assertThat(reader.read(bytes(event)).record().route()).isEqualTo("/x");
    }

    @Test
    @DisplayName("not JSON, not an object, no value, a repeated key and trailing content are refused, without the value in the message")
    void unreadableRefused() {
        assertThatThrownBy(() -> reader.read(null)).isInstanceOf(InvalidActivityRecordException.class);
        assertThatThrownBy(() -> reader.read(utf8("[]"))).isInstanceOf(InvalidActivityRecordException.class);
        assertThatThrownBy(() -> reader.read(utf8("secret-patient-name")))
                .isInstanceOf(InvalidActivityRecordException.class)
                .message().doesNotContain("secret-patient-name");
        assertThatThrownBy(() -> reader.read(new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'}))
                .isInstanceOf(InvalidActivityRecordException.class);
        assertThatThrownBy(() -> reader.read(utf8("{\"time\":\"2026-12-06T09:15:30Z\",\"time\":\"2026-12-06T09:15:31Z\"}")))
                .isInstanceOf(InvalidActivityRecordException.class);
        assertThatThrownBy(() -> reader.read(utf8(example() + " {}")))
                .isInstanceOf(InvalidActivityRecordException.class);
    }

    @Test
    @DisplayName("a refusal names the field, never its value")
    void refusalNeverQuotesTheValue() {
        ObjectNode event = example();
        event.put("status", "patient-7-secret");

        assertThatThrownBy(() -> reader.read(bytes(event)))
                .isInstanceOf(InvalidActivityRecordException.class)
                .hasMessageContaining("status")
                .message().doesNotContain("patient-7-secret");
    }

    private void assertRefused(String field, Object value) {
        ObjectNode event = example();
        event.putPOJO(field, value);
        assertThatThrownBy(() -> reader.read(bytes(event)))
                .as("%s = %s", field, value.toString().length() > 40 ? "(long)" : value)
                .isInstanceOf(InvalidActivityRecordException.class)
                .hasMessageContaining(field);
    }

    private void assertAccepted(String field, String value) {
        ObjectNode event = example();
        event.put(field, value);
        assertThat(reader.read(bytes(event)).record()).as(field).isNotNull();
    }

    private static ObjectNode example() {
        try (InputStream in = ActivityRecordReaderTest.class.getResourceAsStream("/contract/activity-record-v1.json")) {
            return (ObjectNode) JSON.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] bytes(ObjectNode event) {
        return JSON.writeValueAsBytes(event);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
