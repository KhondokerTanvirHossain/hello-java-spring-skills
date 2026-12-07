package com.elioo.gateway.edge;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * What the edge needs from its environment: the proxies in front of the gateway whose
 * {@code X-Forwarded-For} is believed (CIDR blocks), and the origins a browser may call from.
 * Both are empty by default: no proxy is trusted, and CORS is off.
 */
@ConfigurationProperties("elioo.gateway")
public record EdgeProperties(List<String> trustedProxies, Cors cors) {

    public EdgeProperties {
        trustedProxies = trustedProxies == null ? List.of() : trustedProxies.stream().filter(p -> !p.isBlank()).toList();
        cors = cors == null ? new Cors(List.of()) : cors;
    }

    /** CORS stays off while {@code allowedOrigins} is empty, and never allows credentials. */
    public record Cors(List<String> allowedOrigins) {

        public Cors {
            allowedOrigins = allowedOrigins == null ? List.of() : allowedOrigins.stream().filter(o -> !o.isBlank()).toList();
        }
    }
}
