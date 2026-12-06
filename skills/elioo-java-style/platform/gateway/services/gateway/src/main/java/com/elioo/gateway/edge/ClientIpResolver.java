package com.elioo.gateway.edge;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

/**
 * The client's address: the remote address, or, when that is a trusted proxy, the first untrusted
 * entry of {@code X-Forwarded-For} read from the right. An entry a client wrote cannot be reached by
 * the walk unless every proxy to its right is trusted.
 */
@Component
public class ClientIpResolver {

    private static final Pattern IPV4 = Pattern.compile(
            "(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])");
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private static final String UNKNOWN = "unknown";

    private final List<Cidr> trusted;

    public ClientIpResolver(EdgeProperties edge) {
        this.trusted = edge.trustedProxies().stream().map(String::trim).map(Cidr::parse).toList();
    }

    /** True when the request's remote address is one of the trusted proxies. */
    public boolean isTrustedRemote(ServerHttpRequest request) {
        String remote = remote(request);
        return isValid(remote) && isTrusted(remote);
    }

    public String resolve(ServerHttpRequest request) {
        String remote = remote(request);
        if (!isValid(remote) || !isTrusted(remote)) {
            return remote;
        }
        List<String> entries = forwarded(request);
        String lastValid = remote;
        for (int i = entries.size() - 1; i >= 0; i--) {
            String entry = entries.get(i);
            if (!isValid(entry)) {
                return lastValid;
            }
            if (!isTrusted(entry)) {
                return entry;
            }
            lastValid = entry;
        }
        return lastValid;
    }

    private boolean isTrusted(String address) {
        return trusted.stream().anyMatch(cidr -> cidr.contains(address));
    }

    private static String remote(ServerHttpRequest request) {
        InetSocketAddress socket = request.getRemoteAddress();
        if (socket == null) {
            return UNKNOWN;
        }
        InetAddress address = socket.getAddress();
        if (address == null) {
            return UNKNOWN;
        }
        String text = address.getHostAddress();
        int scope = text.indexOf('%');
        return scope < 0 ? text : text.substring(0, scope);
    }

    private static List<String> forwarded(ServerHttpRequest request) {
        List<String> entries = new ArrayList<>();
        for (String line : request.getHeaders().getOrDefault("X-Forwarded-For", List.of())) {
            for (String part : line.split(",", -1)) {
                entries.add(part.trim());
            }
        }
        return entries;
    }

    /** A literal address only: never a name, which would send the matcher to DNS. */
    private static boolean isValid(String entry) {
        if (IPV4.matcher(entry).matches()) {
            return true;
        }
        if (entry.indexOf(':') < 0 || !IPV6_CHARS.matcher(entry).matches()) {
            return false;
        }
        try {
            return InetAddress.getByName(entry) != null;
        } catch (UnknownHostException | RuntimeException e) {
            return false;
        }
    }

    /**
     * An address block such as {@code 10.0.0.0/8} or {@code fd00::/8}; a bare address is a block of one.
     * Compared as bytes, so no name is ever looked up. (Spring Security's IpAddressMatcher does the
     * same work but its signatures need the servlet API, which a reactive gateway does not carry.)
     */
    private record Cidr(byte[] network, int bits) {

        static Cidr parse(String text) {
            int slash = text.indexOf('/');
            String address = slash < 0 ? text : text.substring(0, slash);
            if (!isValid(address)) {
                throw new IllegalArgumentException("Not an address block: " + text);
            }
            byte[] bytes = bytes(address);
            int bits = slash < 0 ? bytes.length * 8 : Integer.parseInt(text.substring(slash + 1));
            if (bits < 0 || bits > bytes.length * 8) {
                throw new IllegalArgumentException("Not an address block: " + text);
            }
            return new Cidr(bytes, bits);
        }

        boolean contains(String address) {
            byte[] candidate = bytes(address);
            if (candidate.length != network.length) {
                return false;
            }
            int whole = bits / 8;
            for (int i = 0; i < whole; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            int rest = bits % 8;
            if (rest == 0) {
                return true;
            }
            int mask = 0xFF << (8 - rest) & 0xFF;
            return (candidate[whole] & mask) == (network[whole] & mask);
        }

        private static byte[] bytes(String address) {
            try {
                return InetAddress.getByName(address).getAddress();
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("Not an address: " + address, e);
            }
        }
    }
}
