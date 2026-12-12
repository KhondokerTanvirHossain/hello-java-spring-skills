package com.elioo.analytics.smt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.Map;

import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.errors.DataException;
import org.apache.kafka.connect.source.SourceRecord;
import org.junit.jupiter.api.Test;

class HmacHashTest {

    private static final String KEY_B64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    private static final String VALUE = "0190a1b2-0000-7000-8000-000000000001";
    private static final byte[] KEY = Base64.getDecoder().decode(KEY_B64);

    private static final Schema KEY_SCHEMA = SchemaBuilder.struct().field("id", Schema.STRING_SCHEMA).build();
    private static final Schema VALUE_SCHEMA = SchemaBuilder.struct()
            .field("tenant_id", Schema.OPTIONAL_STRING_SCHEMA)
            .field("id", Schema.STRING_SCHEMA)
            .field("patient_id", Schema.OPTIONAL_STRING_SCHEMA)
            .field("number", Schema.OPTIONAL_INT64_SCHEMA)
            .field("note", Schema.OPTIONAL_STRING_SCHEMA)
            .build();

    private static HmacHash<SourceRecord> transform(String columns, String tenantField, String keyB64) {
        HmacHash<SourceRecord> smt = new HmacHash<>();
        smt.configure(Map.of("hmac.key", keyB64, "columns", columns, "tenant.field", tenantField));
        return smt;
    }

    private static SourceRecord record(String topic, String tenant, String patientId) {
        Struct key = new Struct(KEY_SCHEMA).put("id", VALUE);
        Struct value = new Struct(VALUE_SCHEMA)
                .put("tenant_id", tenant)
                .put("id", VALUE)
                .put("patient_id", patientId)
                .put("number", 42L)
                .put("note", "n");
        return new SourceRecord(null, null, topic, null, KEY_SCHEMA, key, VALUE_SCHEMA, value);
    }

    @Test
    void systemKeyVector() {
        assertThat(HmacHash.hash(KEY, VALUE))
                .isEqualTo("62193d6a8d37b72f878339367b17f487e58acbf0383b0ff6410f187770a7f2de");
    }

    @Test
    void tenantKeyVectorAcme() {
        assertThat(HmacHash.hash(HmacHash.tenantKey(KEY, "acme"), VALUE))
                .isEqualTo("d65a0cca399d741976a4b95469fbad94b34561752911aa4eab8ea19baf5e68f3");
    }

    @Test
    void tenantKeyVectorDashedSlug() {
        assertThat(HmacHash.hash(HmacHash.tenantKey(KEY, "north-east"), VALUE))
                .isEqualTo("53913e47415c30f1338c7c1dfc2842f47a3182e4745b4029e51a9c871befffa2");
    }

    @Test
    void sameIdDifferentTenantsDiffer() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "tenant_id", KEY_B64);

        Struct a = (Struct) smt.apply(record("svc.t_acme.appointment", "acme", "p-1")).value();
        Struct b = (Struct) smt.apply(record("svc.t_north_east.appointment", "north-east", "p-1")).value();

        assertThat(a.getString("patient_id")).isEqualTo(HmacHash.hash(HmacHash.tenantKey(KEY, "acme"), "p-1"));
        assertThat(b.getString("patient_id")).isNotEqualTo(a.getString("patient_id"));
    }

    @Test
    void hashedPrimaryKeyIsHashedInKeyAndValue() {
        HmacHash<SourceRecord> smt = transform("appointment.id", "", KEY_B64);

        SourceRecord out = smt.apply(record("svc.public.appointment", "acme", "p-1"));

        String expected = HmacHash.hash(KEY, VALUE);
        assertThat(((Struct) out.key()).getString("id")).isEqualTo(expected);
        assertThat(((Struct) out.value()).getString("id")).isEqualTo(expected);
        assertThat(out.keySchema().field("id").schema().type()).isEqualTo(Schema.Type.STRING);
        assertThat(((Struct) out.value()).getString("note")).isEqualTo("n");
    }

    @Test
    void onlyListedTableIsTouched() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "", KEY_B64);

        Struct touched = (Struct) smt.apply(record("svc.public.appointment", "acme", "p-1")).value();
        Struct untouched = (Struct) smt.apply(record("svc.public.doctor", "acme", "p-1")).value();

        assertThat(touched.getString("patient_id")).isEqualTo(HmacHash.hash(KEY, "p-1"));
        assertThat(untouched.getString("patient_id")).isEqualTo("p-1");
    }

    @Test
    void nullStaysNull() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "", KEY_B64);

        SourceRecord out = smt.apply(record("svc.public.appointment", "acme", null));

        assertThat(((Struct) out.value()).get("patient_id")).isNull();
        assertThat(out.valueSchema().field("patient_id").schema().isOptional()).isTrue();
    }

    @Test
    void shortKeyIsRefused() {
        String sixteen = Base64.getEncoder().encodeToString(new byte[16]);
        HmacHash<SourceRecord> smt = new HmacHash<>();

        assertThatThrownBy(() -> smt.configure(Map.of("hmac.key", sixteen, "columns", "a.b")))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("hmac.key must be at least 32 bytes");
    }

    @Test
    void missingTenantIsRefusedOutsideHeartbeat() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id,cdc_heartbeat.id", "tenant_id", KEY_B64);

        assertThatThrownBy(() -> smt.apply(record("svc.t_acme.appointment", null, "p-1")))
                .isInstanceOf(DataException.class);

        Struct beat = (Struct) smt.apply(record("svc.platform.cdc_heartbeat", null, "p-1")).value();
        assertThat(beat.getString("id")).isEqualTo(HmacHash.hash(KEY, VALUE));
    }

    @Test
    void integralNumbersAreHashedAsText() {
        HmacHash<SourceRecord> smt = transform("appointment.number", "", KEY_B64);

        Struct out = (Struct) smt.apply(record("svc.public.appointment", "acme", "p-1")).value();

        assertThat(out.getString("number")).isEqualTo(HmacHash.hash(KEY, "42"));
    }

    @Test
    void bytesAndStructFieldsAreRefused() {
        Schema inner = SchemaBuilder.struct().field("x", Schema.STRING_SCHEMA).build();
        Schema schema = SchemaBuilder.struct()
                .field("raw", Schema.BYTES_SCHEMA).field("nested", inner).build();
        Struct value = new Struct(schema).put("raw", new byte[] {1}).put("nested", new Struct(inner).put("x", "y"));
        SourceRecord record = new SourceRecord(null, null, "svc.public.t", null, null, null, schema, value);

        assertThatThrownBy(() -> transform("t.raw", "", KEY_B64).apply(record)).isInstanceOf(DataException.class);
        assertThatThrownBy(() -> transform("t.nested", "", KEY_B64).apply(record)).isInstanceOf(DataException.class);
    }

    @Test
    void aSchemalessValueOnAHashedTableIsRefused() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "", KEY_B64);
        SourceRecord map = new SourceRecord(null, null, "svc.public.appointment", null, KEY_SCHEMA,
                new Struct(KEY_SCHEMA).put("id", VALUE), null, Map.of("patient_id", "p-1"));
        SourceRecord text = new SourceRecord(null, null, "svc.public.appointment", null, KEY_SCHEMA,
                new Struct(KEY_SCHEMA).put("id", VALUE), Schema.STRING_SCHEMA, "p-1");

        assertThatThrownBy(() -> smt.apply(map)).isInstanceOf(DataException.class).hasMessageContaining("value")
                .hasMessageContaining("not a Struct");
        assertThatThrownBy(() -> smt.apply(text)).isInstanceOf(DataException.class).hasMessageContaining("value");
    }

    @Test
    void aSchemalessKeyOnAHashedTableIsRefused() {
        HmacHash<SourceRecord> smt = transform("appointment.id", "", KEY_B64);
        SourceRecord record = new SourceRecord(null, null, "svc.public.appointment", null, null,
                Map.of("id", VALUE), VALUE_SCHEMA, new Struct(VALUE_SCHEMA).put("id", VALUE));

        assertThatThrownBy(() -> smt.apply(record)).isInstanceOf(DataException.class).hasMessageContaining("key")
                .hasMessageContaining("not a Struct");
    }

    @Test
    void aTombstonePassesThrough() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "", KEY_B64);
        SourceRecord tombstone = new SourceRecord(null, null, "svc.public.appointment", null, KEY_SCHEMA,
                new Struct(KEY_SCHEMA).put("id", VALUE), null, null);

        SourceRecord out = smt.apply(tombstone);

        assertThat(out.value()).isNull();
        assertThat(out.key()).isEqualTo(tombstone.key());
    }

    @Test
    void aNullKeyPassesThrough() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "", KEY_B64);
        Struct value = new Struct(VALUE_SCHEMA)
                .put("tenant_id", "acme")
                .put("id", VALUE)
                .put("patient_id", VALUE)
                .put("number", 42L)
                .put("note", "n");
        SourceRecord keyless = new SourceRecord(null, null, "svc.public.appointment", null, null, null,
                VALUE_SCHEMA, value);

        SourceRecord out = smt.apply(keyless);

        assertThat(out.key()).isNull();
        assertThat(((Struct) out.value()).getString("patient_id")).isEqualTo(HmacHash.hash(KEY, VALUE));
        assertThat(((Struct) out.value()).getString("note")).isEqualTo("n");
    }

    @Test
    void aSchemalessRecordOnAnUnlistedTableIsLeftAlone() {
        HmacHash<SourceRecord> smt = transform("appointment.patient_id", "", KEY_B64);
        SourceRecord record = new SourceRecord(null, null, "svc.public.doctor", null, null, null, null, Map.of("a", "b"));

        assertThat(smt.apply(record).value()).isEqualTo(Map.of("a", "b"));
    }
}
