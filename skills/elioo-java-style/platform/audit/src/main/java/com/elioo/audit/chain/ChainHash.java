package com.elioo.audit.chain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * A stream's hash chain (GUIDE §17): each row's hash is {@code hex(SHA-256(prev_hash ‖ canonical JSON))}
 * over UTF-8, the first row's {@code prev_hash} is {@link #GENESIS}. Editing, removing or inserting a row
 * breaks every hash after it.
 */
public final class ChainHash {

    /** The first row's {@code prev_hash}: 64 zeros. */
    public static final String GENESIS = "0".repeat(64);

    private ChainHash() {
    }

    /** The hash of {@code row}, chained to {@code prevHash}: 64 lower-case hex digits. */
    public static String next(String prevHash, ChainRow row) {
        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java runtime has SHA-256", e);
        }
        sha256.update(prevHash.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(sha256.digest(CanonicalJson.of(row).getBytes(StandardCharsets.UTF_8)));
    }
}
