package com.elioo.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

class ClientIpResolverTest {

    private final ClientIpResolver resolver =
            new ClientIpResolver(new EdgeProperties(List.of("10.0.0.0/8", "fd00::/8"), null));

    private String resolve(String remote, String... forwardedFor) throws Exception {
        MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress(InetAddress.getByName(remote), 4000));
        if (forwardedFor.length > 0) {
            builder.header("X-Forwarded-For", forwardedFor);
        }
        return resolver.resolve(builder.build());
    }

    @Test
    void untrustedRemoteIsTheClient() throws Exception {
        assertThat(resolve("203.0.113.9", "1.2.3.4")).isEqualTo("203.0.113.9");
    }

    @Test
    void rightMostUntrustedWins() throws Exception {
        assertThat(resolve("10.0.0.5", "6.6.6.6, 198.51.100.7, 10.0.0.9")).isEqualTo("198.51.100.7");
    }

    @Test
    void spoofedTrustedEntryIsSkippedFromTheRight() throws Exception {
        assertThat(resolve("10.0.0.5", "10.9.9.9, 198.51.100.7")).isEqualTo("198.51.100.7");
    }

    @Test
    void severalHeaderLinesAreOneList() throws Exception {
        assertThat(resolve("10.0.0.5", "6.6.6.6", "198.51.100.7, 10.0.0.9")).isEqualTo("198.51.100.7");
    }

    @Test
    void malformedEntryEndsTheWalk() throws Exception {
        assertThat(resolve("10.0.0.5", "198.51.100.7, not-an-ip, 10.0.0.9")).isEqualTo("10.0.0.9");
        assertThat(resolve("10.0.0.5", "198.51.100.7, 1.2.3.256")).isEqualTo("10.0.0.5");
        assertThat(resolve("10.0.0.5", "198.51.100.7, evil.example.org")).isEqualTo("10.0.0.5");
        assertThat(resolve("10.0.0.5", "198.51.100.7, ")).isEqualTo("10.0.0.5");
    }

    @Test
    void allTrustedGivesLeftMost() throws Exception {
        assertThat(resolve("10.0.0.5", "10.1.1.1, 10.2.2.2")).isEqualTo("10.1.1.1");
    }

    @Test
    void noForwardedHeaderGivesTheTrustedRemote() throws Exception {
        assertThat(resolve("10.0.0.5")).isEqualTo("10.0.0.5");
    }

    @Test
    void ipv6() throws Exception {
        assertThat(resolve("2001:db8::1", "1.2.3.4")).isEqualTo("2001:db8:0:0:0:0:0:1");
        assertThat(resolve("fd00::5", "2001:db8::77, fd00::9")).isEqualTo("2001:db8::77");
        assertThat(resolve("fd00::5", "2001:db8::77, [::1]:80")).isEqualTo("fd00::5".replace("fd00::5", "fd00:0:0:0:0:0:0:5"));
    }

    @Test
    void trustedRemoteIsKnown() throws Exception {
        MockServerHttpRequest trusted = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress(InetAddress.getByName("10.1.2.3"), 1)).build();
        MockServerHttpRequest other = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress(InetAddress.getByName("11.1.2.3"), 1)).build();
        assertThat(resolver.isTrustedRemote(trusted)).isTrue();
        assertThat(resolver.isTrustedRemote(other)).isFalse();
    }
}
