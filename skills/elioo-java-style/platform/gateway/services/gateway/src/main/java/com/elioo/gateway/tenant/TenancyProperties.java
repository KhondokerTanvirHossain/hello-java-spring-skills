package com.elioo.gateway.tenant;

import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Where the tenant registry is read from and which routes are tenant routes (switch: {@code elioo.tenancy.enabled}).
 *
 * @param topic            the registry topic
 * @param bootstrapServers the Kafka brokers
 * @param kafka            extra consumer settings (SASL); the fixed ones in {@link TenantFeed} always win
 * @param feedEnabled      false only in integration tests that load the directory by hand
 * @param groups           the route groups
 * @param signIn           web sign-in settings
 */
@ConfigurationProperties("elioo.gateway.tenancy")
@Validated
public record TenancyProperties(
        @DefaultValue("platform.tenant.v1") String topic,
        String bootstrapServers,
        @DefaultValue Map<String, String> kafka,
        @DefaultValue("true") boolean feedEnabled,
        @Valid List<RouteGroup> groups,
        @DefaultValue SignIn signIn) {

    public TenancyProperties {
        groups = groups == null ? List.of() : List.copyOf(groups);
    }

    /**
     * Never the values of {@code kafka}: a SASL login holds a password (D17, P32). Its keys only, and {@code none}
     * for a null or empty map. {@code groups} and {@code signIn} print through their own explicit {@code toString},
     * which names each field it shows, so a field added to them later stays out until someone adds it there.
     */
    @Override
    public String toString() {
        return "TenancyProperties[topic=" + topic + ", bootstrapServers=" + bootstrapServers + ", kafka="
                + (kafka == null || kafka.isEmpty() ? "none" : kafka.keySet()) + ", feedEnabled=" + feedEnabled
                + ", groups=" + groups + ", signIn=" + signIn + "]";
    }

    /** Web sign-in settings. */
    public record SignIn(@DefaultValue("false") boolean tenantCodePage) {

        /** Names each field it shows: a field added later is not printed until it is added here (D17, P32). */
        @Override
        public String toString() {
            return "SignIn[tenantCodePage=" + tenantCodePage + "]";
        }
    }
}
