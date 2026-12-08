package com.elioo.analytics.smt;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.connect.connector.ConnectRecord;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.errors.DataException;
import org.apache.kafka.connect.transforms.Transformation;

/**
 * Adds {@code tenant_id} as the first field of key and value, read from the schema segment of the
 * pre-routing topic {@code <prefix>.<schema>.<table>}: {@code t_north_east} gives {@code north-east}.
 * Schema {@code platform} passes unchanged; any other schema is refused.
 */
public class TenantId<R extends ConnectRecord<R>> implements Transformation<R> {

    static final String FIELD = "tenant_id";
    private static final String TENANT_PREFIX = "t_";
    private static final String PLATFORM_SCHEMA = "platform";

    private final Map<Schema, Schema> schemas = new ConcurrentHashMap<>();

    @Override
    public void configure(Map<String, ?> configs) {
        // nothing to configure
    }

    @Override
    public R apply(R record) {
        String[] parts = record.topic().split("\\.");
        if (parts.length < 3) {
            throw new DataException("topic " + record.topic() + " is not <prefix>.<schema>.<table>");
        }
        String schemaName = parts[parts.length - 2];
        if (PLATFORM_SCHEMA.equals(schemaName)) {
            return record;
        }
        if (!schemaName.startsWith(TENANT_PREFIX) || schemaName.length() == TENANT_PREFIX.length()) {
            throw new DataException("record from schema " + schemaName + " is neither a tenant nor platform");
        }
        String tenant = schemaName.substring(TENANT_PREFIX.length()).replace('_', '-');

        Schema keySchema = record.keySchema();
        Object key = record.key();
        if (key instanceof Struct struct) {
            keySchema = withTenant(struct.schema());
            key = withTenant(struct, keySchema, tenant);
        }
        Schema valueSchema = record.valueSchema();
        Object value = record.value();
        if (value instanceof Struct struct) {
            valueSchema = withTenant(struct.schema());
            value = withTenant(struct, valueSchema, tenant);
        }
        return record.newRecord(record.topic(), record.kafkaPartition(), keySchema, key, valueSchema, value,
                record.timestamp());
    }

    private Schema withTenant(Schema source) {
        return schemas.computeIfAbsent(source, s -> {
            SchemaBuilder builder = SchemaCopy.structLike(s).field(FIELD, Schema.STRING_SCHEMA);
            for (Field field : s.fields()) {
                builder.field(field.name(), field.schema());
            }
            return builder.build();
        });
    }

    private static Struct withTenant(Struct source, Schema target, String tenant) {
        Struct out = new Struct(target).put(FIELD, tenant);
        for (Field field : source.schema().fields()) {
            out.put(field.name(), source.get(field));
        }
        return out;
    }

    @Override
    public ConfigDef config() {
        return new ConfigDef();
    }

    @Override
    public void close() {
        schemas.clear();
    }
}
