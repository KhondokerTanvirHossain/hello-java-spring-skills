package com.elioo.tenants.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * A port that stays down for the whole test run (GUIDE §11): a socket bound to 127.0.0.1 that never listens, held open
 * until the JVM ends, so a connection to it is refused. A fixed port (such as 1) or one picked free and then closed may be
 * another process's.
 */
public final class DownPort {

    private static final Socket HELD = hold();
    /** The port; nothing answers on it. */
    public static final int PORT = HELD.getLocalPort();

    private DownPort() {
    }

    /** {@code http://127.0.0.1:<port>}, with no trailing slash. */
    public static String url() {
        return "http://127.0.0.1:" + PORT;
    }

    private static Socket hold() {
        try {
            Socket socket = new Socket();
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot hold a port on 127.0.0.1", e);
        }
    }
}
