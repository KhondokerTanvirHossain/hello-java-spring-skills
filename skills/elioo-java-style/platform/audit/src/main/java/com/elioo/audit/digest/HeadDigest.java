package com.elioo.audit.digest;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Where every stream's chain ended at one moment, signed (GUIDE §17). Kept outside the database, a digest
 * is what catches someone who can rewrite the database: a chain recomputed after an edit no longer ends
 * at the hash the digest remembers.
 *
 * <p>Stored as {@code audit-heads-<yyyyMMdd'T'HHmmss'Z'>.json}, one JSON object: {@code createdAt}
 * (ISO-8601 UTC), {@code heads} ({@code stream}, {@code lastSeq}, {@code lastHash}) and {@code signature}
 * (see {@link DigestSigner}).
 *
 * @param createdAt when the heads were read
 * @param heads     one per stream
 * @param signature hex HMAC-SHA-256 over the canonical {@code createdAt} and {@code heads}; null unsigned
 */
public record HeadDigest(Instant createdAt, List<Head> heads, String signature) {

    private static final DateTimeFormatter NAME_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final Pattern NAME = Pattern.compile("audit-heads-\\d{8}T\\d{6}Z\\.json");
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public HeadDigest {
        Objects.requireNonNull(createdAt, "createdAt");
        heads = List.copyOf(heads);
    }

    /**
     * One stream's head.
     *
     * @param stream   {@code <topic>:<partition>} or {@code console}
     * @param lastSeq  the seq of the stream's last row
     * @param lastHash that row's hash
     */
    public record Head(String stream, long lastSeq, String lastHash) {

        public Head {
            Objects.requireNonNull(stream, "stream");
            Objects.requireNonNull(lastHash, "lastHash");
        }
    }

    /** The file or object name: {@code audit-heads-<yyyyMMdd'T'HHmmss'Z'>.json}. */
    public String name() {
        return "audit-heads-" + NAME_TIME.format(createdAt) + ".json";
    }

    /** True for a digest's name and nothing else: no directory part, so a name can never leave the destination. */
    public static boolean isName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /** The digest as its file holds it: UTF-8 JSON. */
    public byte[] toJson() {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("createdAt", createdAt.toString());
        ArrayNode list = json.putArray("heads");
        for (Head head : heads) {
            list.addObject()
                    .put("stream", head.stream())
                    .put("lastSeq", head.lastSeq())
                    .put("lastHash", head.lastHash());
        }
        json.put("signature", signature);
        return MAPPER.writeValueAsBytes(json);
    }

    /**
     * Reads a digest file.
     *
     * @throws IllegalArgumentException the bytes are not a digest; the message names the field, never a value
     */
    public static HeadDigest fromJson(byte[] json) {
        JsonNode digest;
        try {
            digest = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("not a head digest: not one JSON value without repeated keys", e);
        }
        if (digest == null || !digest.isObject()) {
            throw new IllegalArgumentException("not a head digest: not a JSON object");
        }
        Instant createdAt;
        try {
            createdAt = Instant.parse(text(digest, "createdAt"));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("not a head digest: createdAt is not an ISO-8601 instant", e);
        }
        JsonNode list = digest.get("heads");
        if (list == null || !list.isArray()) {
            throw new IllegalArgumentException("not a head digest: heads is not an array");
        }
        List<Head> heads = new ArrayList<>(list.size());
        for (JsonNode head : list.values()) {
            JsonNode lastSeq = head.get("lastSeq");
            if (!head.isObject() || lastSeq == null || !lastSeq.isIntegralNumber() || !lastSeq.canConvertToLong()) {
                throw new IllegalArgumentException("not a head digest: a head has no whole-number lastSeq");
            }
            heads.add(new Head(text(head, "stream"), lastSeq.longValue(), text(head, "lastHash")));
        }
        JsonNode signature = digest.get("signature");
        if (signature != null && !signature.isNull() && !signature.isString()) {
            throw new IllegalArgumentException("not a head digest: signature is not a string");
        }
        return new HeadDigest(createdAt, heads, signature == null || signature.isNull() ? null : signature.stringValue());
    }

    private static String text(JsonNode node, String name) {
        JsonNode field = node.get(name);
        if (field == null || !field.isString()) {
            throw new IllegalArgumentException("not a head digest: " + name + " is not a string");
        }
        return field.stringValue();
    }
}
