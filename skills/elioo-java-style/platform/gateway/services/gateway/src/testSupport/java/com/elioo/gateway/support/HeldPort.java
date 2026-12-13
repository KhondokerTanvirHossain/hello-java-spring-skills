package com.elioo.gateway.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * A port that must stay down (guide §11): a socket bound to 127.0.0.1 that never listens. While it is held no other
 * process can take the port, and every connection to it is refused; a fixed port such as 1, or a port picked free and
 * closed again, promises neither.
 */
public final class HeldPort {

    private HeldPort() {
    }

    /** Bound now; the caller holds it for as long as the port must stay down (close it, or keep it for the JVM). */
    public static Socket hold() {
        Socket socket = new Socket();
        try {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return socket;
    }

    /** {@code 127.0.0.1:<port>} of a held socket. */
    public static String address(Socket held) {
        return "127.0.0.1:" + held.getLocalPort();
    }
}
