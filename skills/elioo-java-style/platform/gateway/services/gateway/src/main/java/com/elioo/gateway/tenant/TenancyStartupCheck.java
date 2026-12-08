package com.elioo.gateway.tenant;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuses to start on tenancy settings that cannot work, with a message that names the setting. Always present,
 * so tenancy settings left behind with the switch off are caught too.
 */
@Component
@EnableConfigurationProperties(TenancyProperties.class)
public class TenancyStartupCheck implements InitializingBean {

    private static final String SWITCH = "elioo.tenancy.enabled";

    private final TenancyProperties properties;
    private final boolean enabled;
    private final String provider;

    public TenancyStartupCheck(TenancyProperties properties, Environment environment) {
        this.properties = properties;
        this.enabled = environment.getProperty(SWITCH, Boolean.class, false);
        this.provider = environment.getProperty("elioo.gateway.auth.provider", "keycloak");
    }

    @Override
    public void afterPropertiesSet() {
        if (!enabled) {
            if (!properties.groups().isEmpty()) {
                throw new IllegalStateException("elioo.gateway.tenancy.groups configured but " + SWITCH
                        + " is false: set it to true, or remove the groups");
            }
            return;
        }
        if ("firebase".equalsIgnoreCase(provider)) {
            throw new IllegalStateException(SWITCH + "=true: tenancy needs the keycloak provider, but "
                    + "elioo.gateway.auth.provider is firebase");
        }
        if (properties.groups().isEmpty()) {
            throw new IllegalStateException(SWITCH + "=true but elioo.gateway.tenancy.groups is empty: "
                    + "configure at least one route group");
        }
        if (properties.feedEnabled()
                && (properties.bootstrapServers() == null || properties.bootstrapServers().isBlank())) {
            throw new IllegalStateException(SWITCH + "=true but elioo.gateway.tenancy.bootstrap-servers "
                    + "(KAFKA_BOOTSTRAP_SERVERS) is empty: set it");
        }
    }
}
