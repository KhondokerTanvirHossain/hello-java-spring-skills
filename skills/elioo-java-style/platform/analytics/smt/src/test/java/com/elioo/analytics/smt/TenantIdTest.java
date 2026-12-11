package com.elioo.analytics.smt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.errors.DataException;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.Test;

class TenantIdTest {

    private static final Schema KEY_SCHEMA = SchemaBuilder.struct().field("id", Schema.STRING_SCHEMA).build();
    private static final Schema VALUE_SCHEMA = SchemaBuilder.struct()
            .field("id", Schema.STRING_SCHEMA).field("note", Schema.OPTIONAL_STRING_SCHEMA).build();

    private static SourceRecord record(String topic) {
        return new SourceRecord(null, null, topic, null,
                KEY_SCHEMA, new Struct(KEY_SCHEMA).put("id", "a"),
                VALUE_SCHEMA, new Struct(VALUE_SCHEMA).put("id", "a").put("note", "n"));
    }

    private static TenantId<SourceRecord> transform() {
        TenantId<SourceRecord> smt = new TenantId<>();
        smt.configure(Map.of());
        return smt;
    }

    @Test
    void schemaUnderscoreBecomesSlugDash() {
        SourceRecord out = transform().apply(record("appointment.t_north_east.appointment"));

        Struct key = (Struct) out.key();
        Struct value = (Struct) out.value();
        assertThat(key.schema().fields().get(0).name()).isEqualTo("tenant_id");
        assertThat(value.schema().fields().get(0).name()).isEqualTo("tenant_id");
        assertThat(key.getString("tenant_id")).isEqualTo("north-east");
        assertThat(value.getString("tenant_id")).isEqualTo("north-east");
        assertThat(value.schema().field("tenant_id").schema().isOptional()).isFalse();
        assertThat(value.getString("note")).isEqualTo("n");
        assertThat(key.getString("id")).isEqualTo("a");
    }

    @Test
    void platformSchemaPassesUnchanged() {
        SourceRecord in = record("appointment.platform.cdc_heartbeat");

        assertThat(transform().apply(in)).isSameAs(in);
    }

    @Test
    void otherSchemaIsRefused() {
        assertThatThrownBy(() -> transform().apply(record("appointment.public.appointment")))
                .isInstanceOf(DataException.class)
                .hasMessage("record from schema public is neither a tenant nor platform");
    }
}
