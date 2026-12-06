package com.elioo.audit.chain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ChainHash")
class ChainHashTest {

    /*
     * The vector, produced once outside Java (the JSON is the canonical form written out by hand from the
     * rules; ë is the two UTF-8 bytes c3 ab, \n the two characters backslash and n):
     *
     *   GENESIS=0000000000000000000000000000000000000000000000000000000000000000
     *   json='{"action":"UPDATED",...,"trace_id":"4bf92f3577b34da6a3ce929d0e0e4736"}'   # CANONICAL below
     *   printf '%s%s' "$GENESIS" "$json" | shasum -a 256
     *   5c018bdc98ec1dc85f783f4936ab7b89efb42d02955eaa7e7a6b6f452a70c9af  -
     */
    private static final String CANONICAL = "{\"action\":\"UPDATED\",\"actor\":\"user-7\","
            + "\"actor_roles\":[\"patient\",\"staff\"],\"actor_type\":\"USER\","
            + "\"audit_id\":\"0190f5a2-7b3c-7d4e-8f00-000000000001\","
            + "\"changes\":{\"fee\":{\"after\":1000,\"before\":5.5},\"note\":{\"after\":\"Zoë\\nwaits\",\"before\":null},"
            + "\"status\":{\"after\":\"CANCELLED\",\"before\":\"BOOKED\"}},"
            + "\"client_request_id\":null,\"entity_id\":\"0190f5a2-7b3c-7d4e-8f00-0000000000b1\","
            + "\"entity_type\":\"Booking\",\"occurred_at\":\"2026-12-06T09:30:15.123456Z\",\"purpose\":null,"
            + "\"received_at\":\"2026-12-06T09:30:16.000001Z\",\"seq\":1,\"service\":\"appointment\","
            + "\"service_version\":\"1.4.0\",\"stream\":\"appointment.audit.v1:0\","
            + "\"subject_id\":\"0190f5a2-7b3c-7d4e-8f00-0000000000c1\",\"trace_id\":\"4bf92f3577b34da6a3ce929d0e0e4736\"}";
    private static final String HASH = "5c018bdc98ec1dc85f783f4936ab7b89efb42d02955eaa7e7a6b6f452a70c9af";

    @Test
    @DisplayName("it matches the test vector: the canonical form and SHA-256 over the genesis hash and it")
    void matchesTestVector() {
        ChainRow row = ChainRows.vector();

        assertThat(CanonicalJson.of(row)).isEqualTo(CANONICAL);
        assertThat(ChainHash.GENESIS).isEqualTo("0".repeat(64));
        assertThat(ChainHash.next(ChainHash.GENESIS, row)).isEqualTo(HASH);
    }
}
