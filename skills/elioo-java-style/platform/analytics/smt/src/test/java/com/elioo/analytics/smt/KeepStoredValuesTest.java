package com.elioo.analytics.smt;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.Test;

class KeepStoredValuesTest {

    private static final String PLACEHOLDER = "__debezium_unavailable_value";

    private static final Schema KEY_SCHEMA = SchemaBuilder.struct()
            .field("tenant_id", Schema.STRING_SCHEMA).field("id", Schema.STRING_SCHEMA).build();
    private static final Schema VALUE_SCHEMA = SchemaBuilder.struct()
            .field("tenant_id", Schema.STRING_SCHEMA)
            .field("id", Schema.STRING_SCHEMA)
            .field("note", Schema.OPTIONAL_STRING_SCHEMA)
            .field("reason", Schema.OPTIONAL_STRING_SCHEMA)
            .field("__op", Schema.OPTIONAL_STRING_SCHEMA)
            .field("__source_ts_ms", Schema.OPTIONAL_INT64_SCHEMA)
            .field("__deleted", Schema.OPTIONAL_STRING_SCHEMA)
            .build();

    private static SourceRecord record(String deleted, String note) {
        Struct value = new Struct(VALUE_SCHEMA)
                .put("tenant_id", "acme").put("id", "a").put("note", note).put("reason", "r")
                .put("__op", "d").put("__source_ts_ms", 5L).put("__deleted", deleted);
        return new SourceRecord(null, null, "svc.t_acme.appointment", null,
                KEY_SCHEMA, new Struct(KEY_SCHEMA).put("tenant_id", "acme").put("id", "a"),
                VALUE_SCHEMA, value);
    }

    private static KeepStoredValues<SourceRecord> transform() {
        KeepStoredValues<SourceRecord> smt = new KeepStoredValues<>();
        smt.configure(Map.of());
        return smt;
    }

    private static List<String> names(Schema schema) {
        return schema.fields().stream().map(Field::name).toList();
    }

    @Test
    void deleteKeepsOnlyKeyAndMarkers() {
        SourceRecord out = transform().apply(record("true", "n"));

        assertThat(names(out.valueSchema()))
                .containsExactly("tenant_id", "id", "__op", "__source_ts_ms", "__deleted");
        Struct value = (Struct) out.value();
        assertThat(value.getString("id")).isEqualTo("a");
        assertThat(value.getString("__deleted")).isEqualTo("true");
    }

    @Test
    void unavailablePlaceholderIsDropped() {
        SourceRecord out = transform().apply(record("false", PLACEHOLDER));

        assertThat(names(out.valueSchema()))
                .containsExactly("tenant_id", "id", "reason", "__op", "__source_ts_ms", "__deleted");
        assertThat(((Struct) out.value()).getString("reason")).isEqualTo("r");
    }

    @Test
    void ordinaryUpdatePassesUnchanged() {
        SourceRecord in = record("false", "n");

        assertThat(transform().apply(in)).isSameAs(in);
    }

    @Test
    void customPlaceholderIsHonoured() {
        KeepStoredValues<SourceRecord> smt = new KeepStoredValues<>();
        smt.configure(Map.of("unavailable.value.placeholder", "NOPE"));

        SourceRecord out = smt.apply(record("false", "NOPE"));

        assertThat(names(out.valueSchema())).doesNotContain("note");
    }
}
