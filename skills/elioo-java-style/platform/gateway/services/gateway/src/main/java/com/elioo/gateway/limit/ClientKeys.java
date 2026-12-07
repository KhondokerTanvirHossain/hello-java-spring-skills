package com.elioo.gateway.limit;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * The client address as a bucket key: one canonical text per client, so that {@code ::1} and
 * {@code 0:0:0:0:0:0:0:1}, or an IPv4-mapped address and its IPv4 form, never make two buckets for one
 * client. A client-written {@code X-Forwarded-For} entry arrives unnormalized; the remote address does not.
 */
final class ClientKeys {

    private static final Pattern LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private static final String UNKNOWN = "unknown";

    private ClientKeys() {
    }

    static String canonical(String address) {
        if (address == null || !LITERAL.matcher(address).matches()) {
            return UNKNOWN;
        }
        try {
            // A literal only (the pattern admits no name), so nothing is looked up.
            return InetAddress.getByName(address).getHostAddress();
        } catch (UnknownHostException | RuntimeException e) {
            return UNKNOWN;
        }
    }
}
