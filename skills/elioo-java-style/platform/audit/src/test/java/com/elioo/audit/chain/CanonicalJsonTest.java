package com.elioo.audit.chain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@DisplayName("CanonicalJson")
class CanonicalJsonTest {

    private static String changesOf(String canonical) {
        int start = canonical.indexOf("\"changes\":") + "\"changes\":".length();
        int end = canonical.indexOf(",\"client_request_id\":");
        return canonical.substring(start, end);
    }

    @Test
    @DisplayName("it sorts keys by code point, at every depth, and writes no whitespace")
    void keysSortedNoWhitespace() {
        // U+FB01 sorts before U+1F600 by code point; by UTF-16 unit the surrogate pair (D83D) would come first.
        JsonNode changes = ChainRows.DECIMALS.readTree("""
                { "b" : 1, "😀" : 2, "ﬁ" : 3,
                  "a" : { "d" : true, "c" : [ 3, 1, { "z" : null, "y" : false } ] } }""");

        String canonical = CanonicalJson.of(ChainRows.withChanges(changes));

        List<String> keys = new ArrayList<>(ChainRows.DOUBLES.readTree(canonical).propertyNames());
        assertThat(keys).containsExactly("action", "actor", "actor_roles", "actor_type", "audit_id", "changes",
                "client_request_id", "entity_id", "entity_type", "occurred_at", "purpose", "received_at", "seq",
                "service", "service_version", "stream", "subject_id", "trace_id");
        assertThat(changesOf(canonical))
                .isEqualTo("{\"a\":{\"c\":[3,1,{\"y\":false,\"z\":null}],\"d\":true},\"b\":1,\"ﬁ\":3,"
                        + "\"😀\":2}");
        assertThat(canonical).doesNotContainPattern("\\s");
    }

    @Test
    @DisplayName("it writes integers plainly and other numbers without trailing zeros or an exponent, however they were read")
    void numbersNormalised() {
        String text = "{\"a\": 5.50, \"b\": 1E+3, \"c\": 7.0, \"d\": 12345678901234567890, \"e\": -0.250, \"f\": 42}";
        String expected = "{\"a\":5.5,\"b\":1000,\"c\":7,\"d\":12345678901234567890,\"e\":-0.25,\"f\":42}";
        ObjectNode built = JsonNodeFactory.instance.objectNode()
                .put("a", new BigDecimal("5.50")).put("b", new BigDecimal("1E+3")).put("c", new BigDecimal("7.0"))
                .put("d", new BigDecimal("12345678901234567890")).put("e", new BigDecimal("-0.250")).put("f", 42L);

        assertThat(changesOf(CanonicalJson.of(ChainRows.withChanges(ChainRows.DECIMALS.readTree(text)))))
                .isEqualTo(expected);
        assertThat(changesOf(CanonicalJson.of(ChainRows.withChanges(built)))).isEqualTo(expected);
        assertThat(changesOf(CanonicalJson.of(ChainRows.withChanges(ChainRows.DOUBLES.readTree(
                "{\"a\": 5.50, \"b\": 1E+3, \"c\": 7.0}"))))).isEqualTo("{\"a\":5.5,\"b\":1000,\"c\":7}");
    }

    @Test
    @DisplayName("it keeps non-ASCII text literal and escapes only quote, backslash and control characters")
    void unicodeKeptLiteral() {
        ObjectNode changes = JsonNodeFactory.instance.objectNode()
                .put("note", "é名 \"q\" \\ / \u007f \u0007\u001f\b\f\n\r\t😀");

        assertThat(changesOf(CanonicalJson.of(ChainRows.withChanges(changes))))
                .isEqualTo("{\"note\":\"é名 \\\"q\\\" \\\\ / \u007f \\u0007\\u001f\\b\\f\\n\\r\\t😀\"}");
    }

    @Test
    @DisplayName("it writes times in UTC with exactly six fraction digits")
    void timesMicroseconds() {
        ChainRow row = ChainRows.with(ChainRows.vector().changes(), Instant.parse("2026-12-06T09:30:15.123456789Z"),
                Instant.parse("2026-12-06T09:30:16Z"));

        String canonical = CanonicalJson.of(row);

        assertThat(canonical).contains("\"occurred_at\":\"2026-12-06T09:30:15.123456Z\"")
                .contains("\"received_at\":\"2026-12-06T09:30:16.000000Z\"");
    }

    @Test
    @DisplayName("it refuses a short number whose plain form Postgres numeric could not hold, and keeps one at the limit")
    void hugeExponentRefused() {
        for (String text : new String[] {"{\"x\": 1e999999999}", "{\"x\": 1e-999999999}",
                "{\"x\": 1e131072}", "{\"x\": 1e-16384}"}) {
            ChainRow row = ChainRows.withChanges(ChainRows.DECIMALS.readTree(text));
            assertThatThrownBy(() -> CanonicalJson.of(row)).as(text).isInstanceOf(IllegalArgumentException.class);
        }
        String atLimit = CanonicalJson.of(ChainRows.withChanges(ChainRows.DECIMALS.readTree("{\"x\": 1e131071}")));
        assertThat(changesOf(atLimit)).hasSize("{\"x\":}".length() + 131_072);
        String smallest = CanonicalJson.of(ChainRows.withChanges(ChainRows.DECIMALS.readTree("{\"x\": 1e-16383}")));
        assertThat(changesOf(smallest)).endsWith("1}");
    }

    @Test
    @DisplayName("it refuses a float node: it would hash as the widened double but be stored as the float's text")
    void floatRefused() {
        ObjectNode changes = JsonNodeFactory.instance.objectNode().put("x", 1.1f);

        assertThatThrownBy(() -> CanonicalJson.of(ChainRows.withChanges(changes)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
