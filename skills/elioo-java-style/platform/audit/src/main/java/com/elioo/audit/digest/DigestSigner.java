package com.elioo.audit.digest;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs and checks head digests (GUIDE §17) with HMAC-SHA-256 under {@code AUDIT_DIGEST_KEY}. The
 * signature is taken over this canonical text, UTF-8, pinned by DigestSignerTest's vector:
 * <pre>{"createdAt":"&lt;UTC, six fraction digits&gt;","heads":[{"lastHash":"…","lastSeq":12,"stream":"…"},…]}</pre>
 * keys sorted, no whitespace, heads in the digest's order, strings escaped as in the chain's canonical JSON.
 *
 * <p>The key is held only as the MAC's key: never logged, never in a message.
 */
public final class DigestSigner {

    /** HMAC-SHA-256's own block of strength: a shorter key is a weaker signature. */
    static final int MIN_KEY_BYTES = 32;
    private static final String ALGORITHM = "HmacSHA256";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private final SecretKeySpec key;

    /**
     * @throws IllegalArgumentException the key is shorter than 32 bytes
     */
    public DigestSigner(byte[] key) {
        if (key == null || key.length < MIN_KEY_BYTES) {
            throw new IllegalArgumentException("a digest key needs at least " + MIN_KEY_BYTES + " bytes");
        }
        this.key = new SecretKeySpec(key.clone(), ALGORITHM);
    }

    /** A digest of {@code heads} at {@code at}, to the second (the digest's name carries the second). */
    public HeadDigest sign(Instant at, List<HeadDigest.Head> heads) {
        Instant createdAt = at.truncatedTo(ChronoUnit.SECONDS);
        return new HeadDigest(createdAt, heads, mac(createdAt, heads));
    }

    /** True when the digest's signature is this key's over its own {@code createdAt} and {@code heads}. */
    public boolean valid(HeadDigest digest) {
        if (digest.signature() == null) {
            return false;
        }
        byte[] expected = mac(digest.createdAt(), digest.heads()).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, digest.signature().getBytes(StandardCharsets.UTF_8));
    }

    private String mac(Instant createdAt, List<HeadDigest.Head> heads) {
        Mac mac;
        try {
            mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("every Java runtime has HmacSHA256", e);
        }
        return HexFormat.of().formatHex(mac.doFinal(canonical(createdAt, heads).getBytes(StandardCharsets.UTF_8)));
    }

    static String canonical(Instant createdAt, List<HeadDigest.Head> heads) {
        StringBuilder out = new StringBuilder(64 + heads.size() * 128);
        out.append("{\"createdAt\":");
        string(TIME.format(createdAt), out);
        out.append(",\"heads\":[");
        for (int i = 0; i < heads.size(); i++) {
            HeadDigest.Head head = heads.get(i);
            if (i > 0) {
                out.append(',');
            }
            out.append("{\"lastHash\":");
            string(head.lastHash(), out);
            out.append(",\"lastSeq\":").append(head.lastSeq()).append(",\"stream\":");
            string(head.stream(), out);
            out.append('}');
        }
        return out.append("]}").toString();
    }

    /** The chain's string rule (CanonicalJson): escape {@code "}, {@code \} and characters below U+0020 only. */
    private static void string(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
