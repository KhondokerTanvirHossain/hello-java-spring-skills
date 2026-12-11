package com.elioo.analytics.smt;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.kafka.common.config.AbstractConfig;
import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.connect.connector.ConnectRecord;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.errors.DataException;
import org.apache.kafka.connect.transforms.Transformation;

/**
 * Replaces the listed columns with the lowercase hex HMAC-SHA256 of their text.
 *
 * <p>With {@code tenant.field} set the key is {@code HMAC-SHA256(systemKey, utf8(tenantId))}, so the
 * same id hashes differently per tenant. A record without a tenant uses the system key only on a
 * {@code *.cdc_heartbeat} topic; any other record is refused.
 *
 * <p>A record on a hashed table whose key or value is present but not a {@link Struct} (a schemaless map, a string) is
 * refused with a {@link DataException}: passing it on would publish the listed columns in clear. A null value (a
 * tombstone) or a null key carries no column and passes through.
 */
public class HmacHash<R extends ConnectRecord<R>> implements Transformation<R> {

    public static final String HMAC_KEY = "hmac.key";
    public static final String COLUMNS = "columns";
    public static final String TENANT_FIELD = "tenant.field";

    static final int MIN_KEY_BYTES = 32;
    private static final String HEARTBEAT_TABLE = "cdc_heartbeat";
    private static final String ALGORITHM = "HmacSHA256";

    private static final ConfigDef CONFIG = new ConfigDef()
            .define(HMAC_KEY, ConfigDef.Type.PASSWORD, ConfigDef.NO_DEFAULT_VALUE, ConfigDef.Importance.HIGH,
                    "Base64 of the system key, at least 32 bytes after decoding.")
            .define(COLUMNS, ConfigDef.Type.LIST, List.of(), ConfigDef.Importance.HIGH,
                    "Columns to hash, as <table>.<column>.")
            .define(TENANT_FIELD, ConfigDef.Type.STRING, "", ConfigDef.Importance.MEDIUM,
                    "Value field holding the tenant id; empty hashes with the system key.");

    private byte[] systemKey;
    private Map<String, Set<String>> columnsByTable;
    private String tenantField;
    // Source schema + table -> schema with the hashed fields as STRING. Tasks share the instance's cache.
    private final Map<List<Object>, Schema> schemas = new ConcurrentHashMap<>();

    @Override
    public void configure(Map<String, ?> configs) {
        AbstractConfig config = new AbstractConfig(CONFIG, configs, false);
        Password password = config.getPassword(HMAC_KEY);
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(password.value());
        } catch (IllegalArgumentException e) {
            throw new ConfigException(HMAC_KEY + " is not valid base64");
        }
        if (decoded.length < MIN_KEY_BYTES) {
            throw new ConfigException(HMAC_KEY + " must be at least " + MIN_KEY_BYTES + " bytes");
        }
        this.systemKey = decoded;
        this.tenantField = config.getString(TENANT_FIELD);
        Map<String, Set<String>> byTable = new ConcurrentHashMap<>();
        for (String entry : config.getList(COLUMNS)) {
            int dot = entry.indexOf('.');
            if (dot <= 0 || dot == entry.length() - 1) {
                throw new ConfigException(COLUMNS, entry, "expected <table>.<column>");
            }
            byTable.computeIfAbsent(entry.substring(0, dot), t -> ConcurrentHashMap.newKeySet())
                    .add(entry.substring(dot + 1));
        }
        this.columnsByTable = byTable;
    }

    @Override
    public R apply(R record) {
        String topic = record.topic();
        String table = topic.substring(topic.lastIndexOf('.') + 1);
        Set<String> columns = columnsByTable.get(table);
        if (columns == null) {
            return record;
        }
        Object key = record.key();
        Object value = record.value();
        requireStruct(topic, "key", key);
        requireStruct(topic, "value", value);
        byte[] hashKey = hashKeyFor(topic, table, key, value);

        Schema keySchema = record.keySchema();
        Object newKey = key;
        if (key instanceof Struct struct) {
            Schema schema = hashedSchema(struct.schema(), table, columns);
            keySchema = schema;
            newKey = hashedStruct(struct, schema, columns, hashKey);
        }
        Schema valueSchema = record.valueSchema();
        Object newValue = value;
        if (value instanceof Struct struct) {
            Schema schema = hashedSchema(struct.schema(), table, columns);
            valueSchema = schema;
            newValue = hashedStruct(struct, schema, columns, hashKey);
        }
        return record.newRecord(topic, record.kafkaPartition(), keySchema, newKey, valueSchema, newValue,
                record.timestamp());
    }

    private static void requireStruct(String topic, String part, Object holder) {
        if (holder != null && !(holder instanceof Struct)) {
            throw new DataException("the " + part + " of a record on " + topic + " is a "
                    + holder.getClass().getSimpleName() + ", not a Struct: its columns cannot be hashed, so it is refused"
                    + " rather than published in clear");
        }
    }

    private byte[] hashKeyFor(String topic, String table, Object key, Object value) {
        if (tenantField.isEmpty()) {
            return systemKey;
        }
        String tenant = tenantOf(value);
        if (tenant == null) {
            tenant = tenantOf(key);
        }
        if (tenant != null) {
            return tenantKey(systemKey, tenant);
        }
        if (HEARTBEAT_TABLE.equals(table)) {
            return systemKey;
        }
        throw new DataException("record on " + topic + " has no " + tenantField + " to pick the hash key");
    }

    private String tenantOf(Object holder) {
        if (holder instanceof Struct struct && struct.schema().field(tenantField) != null) {
            Object tenant = struct.get(tenantField);
            return tenant == null ? null : tenant.toString();
        }
        return null;
    }

    private Schema hashedSchema(Schema source, String table, Set<String> columns) {
        return schemas.computeIfAbsent(List.of(source, table), k -> {
            SchemaBuilder builder = SchemaCopy.structLike(source);
            for (Field field : source.fields()) {
                if (columns.contains(field.name())) {
                    builder.field(field.name(),
                            field.schema().isOptional() ? Schema.OPTIONAL_STRING_SCHEMA : Schema.STRING_SCHEMA);
                } else {
                    builder.field(field.name(), field.schema());
                }
            }
            return builder.build();
        });
    }

    private static Struct hashedStruct(Struct source, Schema target, Set<String> columns, byte[] hashKey) {
        Struct out = new Struct(target);
        for (Field field : source.schema().fields()) {
            Object original = source.get(field);
            if (original != null && columns.contains(field.name())) {
                out.put(field.name(), hash(hashKey, textOf(field.name(), original)));
            } else {
                out.put(field.name(), original);
            }
        }
        return out;
    }

    private static String textOf(String column, Object value) {
        if (value instanceof String || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long) {
            return String.valueOf(value);
        }
        throw new DataException("column " + column + " of type " + value.getClass().getSimpleName()
                + " cannot be hashed; only strings and integral numbers can");
    }

    /** Lowercase hex HMAC-SHA256 of the UTF-8 text. */
    static String hash(byte[] key, String text) {
        return HexFormat.of().formatHex(mac(key, text));
    }

    /** The per-tenant key: HMAC-SHA256(systemKey, utf8(tenantId)). */
    static byte[] tenantKey(byte[] systemKey, String tenantId) {
        return mac(systemKey, tenantId);
    }

    private static byte[] mac(byte[] key, String text) {
        try {
            // A fresh Mac per call: Connect runs tasks on separate threads and Mac is not thread-safe.
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(ALGORITHM + " is unavailable", e);
        }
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
