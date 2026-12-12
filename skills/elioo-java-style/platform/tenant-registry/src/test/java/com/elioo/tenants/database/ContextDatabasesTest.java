package com.elioo.tenants.database;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.config.RegistryProperties.Database;
import com.zaxxer.hikari.HikariConfig;

@DisplayName("ContextDatabases")
class ContextDatabasesTest {

    @Test
    @DisplayName("a context database's pool bounds every wait: socket timeout, keepalive and a server-side lock timeout")
    void poolBoundsEveryWait() {
        HikariConfig config = ContextDatabases.config("main", new Database("jdbc:postgresql://db/main", "tenant_provisioner", "pw"));

        assertThat(config.getDataSourceProperties())
                .containsEntry("socketTimeout", "60")
                .containsEntry("tcpKeepAlive", "true")
                .containsEntry("options", "-c lock_timeout=30s");
        assertThat(config.getConnectionTimeout()).isEqualTo(3000);
        assertThat(config.getPoolName()).isEqualTo("context-main");
    }
}
