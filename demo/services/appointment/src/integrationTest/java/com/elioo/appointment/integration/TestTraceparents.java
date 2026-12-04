package com.elioo.appointment.integration;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * W3C {@code traceparent} headers for tests that follow one request through the logs (GUIDE §7,
 * accepted: P42). A test picks the trace id, sends it as the caller's parent, and finds the
 * request's lines by that id: the service continues the caller's trace, so {@code Trace-Id} and
 * {@code traceId} are this id on every line.
 */
public final class TestTraceparents {

    private static final SecureRandom RANDOM = new SecureRandom();

    private TestTraceparents() {
    }

    /** A new trace id: 32 lowercase hex, never all zeros. */
    public static String newTraceId() {
        return nonZeroHex(16);
    }

    /** {@code 00-<traceId>-<new parent span id>-<01 sampled | 00 not sampled>}. */
    public static String header(String traceId, boolean sampled) {
        return "00-" + traceId + "-" + nonZeroHex(8) + (sampled ? "-01" : "-00");
    }

    private static String nonZeroHex(int bytes) {
        byte[] value = new byte[bytes];
        do {
            RANDOM.nextBytes(value);
        } while (isAllZeros(value));
        return HexFormat.of().formatHex(value);
    }

    private static boolean isAllZeros(byte[] value) {
        for (byte b : value) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
