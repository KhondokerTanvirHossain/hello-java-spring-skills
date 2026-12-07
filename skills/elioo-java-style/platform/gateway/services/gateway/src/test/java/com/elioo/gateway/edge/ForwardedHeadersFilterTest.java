package com.elioo.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class ForwardedHeadersFilterTest {

    private final ForwardedHeadersFilter filter =
            new ForwardedHeadersFilter(new ClientIpResolver(new EdgeProperties(List.of("10.0.0.0/8"), null)));

    private HttpHeaders run(String remote, String proto) throws Exception {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("http://api.example/x")
                .remoteAddress(new InetSocketAddress(InetAddress.getByName(remote), 1))
                .header("X-Forwarded-For", "1.1.1.1").header("X-Forwarded-Proto", proto)
                .header("X-Forwarded-Host", "evil.example").header("Forwarded", "for=1.1.1.1");
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put(GatewayAttributes.CLIENT_IP, "198.51.100.7");
        exchange.getAttributes().put(GatewayAttributes.CLIENT_REQUEST_ID, "c-1");
        HttpHeaders incoming = exchange.getRequest().getHeaders();
        return filter.filter(incoming, exchange);
    }

    @Test
    void trustedProxyProtoIsKept() throws Exception {
        HttpHeaders out = run("10.0.0.5", "https");

        assertThat(out.get("X-Forwarded-Proto")).containsExactly("https");
        assertThat(out.get("X-Forwarded-For")).containsExactly("198.51.100.7");
        assertThat(out.get("X-Forwarded-Host")).containsExactly("api.example");
        assertThat(out.containsHeader("Forwarded")).isFalse();
        assertThat(out.getFirst("client-request-id")).isEqualTo("c-1");
    }

    @Test
    void untrustedProtoIsTheRequestsScheme() throws Exception {
        assertThat(run("203.0.113.9", "https").get("X-Forwarded-Proto")).containsExactly("http");
    }

    @Test
    void unknownProtoFromATrustedProxyIsTheRequestsScheme() throws Exception {
        assertThat(run("10.0.0.5", "javascript").get("X-Forwarded-Proto")).containsExactly("http");
    }
}
