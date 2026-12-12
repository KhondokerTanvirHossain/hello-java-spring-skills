package com.elioo.appointment.core.analytics;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code elioo.analytics.*} (P52): how the migrator keeps the service's analytics publication.
 *
 * @param enabled          whether the service publishes to analytics; false in the kit
 * @param service          the service name; {@code cdc_<service>} and {@code analytics_<service>} derive from it
 *                         ({@code analytics.properties} defaults it to {@code spring.application.name})
 * @param sourceSchema     the schema holding the allowlisted tables when the service has no tenancy
 * @param databaseAlias    the database's alias; the heartbeat row's id
 * @param cdcPassword      the CDC login's password, from {@code ANALYTICS_CDC_PASSWORD}; never blank when enabled
 * @param replicationGrant {@code attribute} gives the login the REPLICATION attribute; any other value is a role
 *                         granted to it (a managed database, e.g. {@code rds_replication})
 */
@ConfigurationProperties("elioo.analytics")
public record CdcSettings(
        boolean enabled,
        String service,
        @DefaultValue("appointment") String sourceSchema,
        @DefaultValue("main") String databaseAlias,
        @DefaultValue("") String cdcPassword,
        @DefaultValue("attribute") String replicationGrant) {

    /** Never the password: {@code ***} when set, {@code none} when blank (D17, P32). */
    @Override
    public String toString() {
        return "CdcSettings[enabled=" + enabled + ", service=" + service + ", sourceSchema=" + sourceSchema
                + ", databaseAlias=" + databaseAlias + ", cdcPassword="
                + (cdcPassword == null || cdcPassword.isBlank() ? "none" : "***")
                + ", replicationGrant=" + replicationGrant + "]";
    }
}
