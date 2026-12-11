package com.elioo.analytics.smt;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.common.config.AbstractConfig;
import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.connect.connector.ConnectRecord;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.transforms.Transformation;

/**
 * Keeps the sink's upsert from overwriting stored values with nothing.
 *
 * <p>A delete (value field {@code __deleted} is the string {@code "true"}) keeps only the key's
 * fields, {@code __op}, {@code __source_ts_ms}, {@code __deleted} and {@code tenant_id}. Any value
 * loses a field that equals the unavailable-value placeholder (an unchanged TOAST column).
 */
public class KeepStoredValues<R extends ConnectRecord<R>> implements Transformation<R> {

    public static final String PLACEHOLDER = "unavailable.value.placeholder";

    private static final String DELETED = "__deleted";
    private static final Set<String> MARKERS = Set.of("__op", "__source_ts_ms", DELETED, TenantId.FIELD);

    private static final ConfigDef CONFIG = new ConfigDef()
            .define(PLACEHOLDER, ConfigDef.Type.STRING, "__debezium_unavailable_value",
                    ConfigDef.Importance.MEDIUM, "Value Debezium writes for an unchanged TOAST column.");

    private String placeholder;
    private byte[] placeholderBytes;
    private final Map<List<Object>, Schema> schemas = new ConcurrentHashMap<>();

    @Override
    public void configure(Map<String, ?> configs) {
        this.placeholder = new AbstractConfig(CONFIG, configs, false).getString(PLACEHOLDER);
        this.placeholderBytes = placeholder.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public R apply(R record) {
        if (!(record.value() instanceof Struct value)) {
            return record;
        }
        boolean deleted = "true".equals(fieldOrNull(value, DELETED));
        Set<String> keyFields = new HashSet<>();
        if (deleted && record.key() instanceof Struct key) {
            key.schema().fields().forEach(f -> keyFields.add(f.name()));
        }

        List<String> kept = new ArrayList<>();
        for (Field field : value.schema().fields()) {
            boolean keep = !deleted || keyFields.contains(field.name()) || MARKERS.contains(field.name());
            if (keep && !isPlaceholder(value.get(field))) {
                kept.add(field.name());
            }
        }
        if (kept.size() == value.schema().fields().size()) {
            return record;
        }

        Schema schema = schemas.computeIfAbsent(List.of(value.schema(), kept), k -> {
            SchemaBuilder builder = SchemaCopy.structLike(value.schema());
            for (String name : kept) {
                builder.field(name, value.schema().field(name).schema());
            }
            return builder.build();
        });
        Struct out = new Struct(schema);
        for (String name : kept) {
            out.put(name, value.get(name));
        }
        return record.newRecord(record.topic(), record.kafkaPartition(), record.keySchema(), record.key(),
                schema, out, record.timestamp());
    }

    private static Object fieldOrNull(Struct struct, String name) {
        return struct.schema().field(name) == null ? null : struct.get(name);
    }

    private boolean isPlaceholder(Object stored) {
        if (stored instanceof String text) {
            return placeholder.equals(text);
        }
        if (stored instanceof byte[] bytes) {
            return Arrays.equals(placeholderBytes, bytes);
        }
        if (stored instanceof ByteBuffer buffer) {
            return buffer.duplicate().equals(ByteBuffer.wrap(placeholderBytes));
        }
        return false;
    }

    @Override
    public ConfigDef config() {
        return CONFIG;
    }

    @Override
    public void close() {
        schemas.clear();
    }
}
