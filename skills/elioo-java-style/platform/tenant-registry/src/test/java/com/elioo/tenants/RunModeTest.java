package com.elioo.tenants;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RunMode")
class RunModeTest {

    @Test
    @DisplayName("no flag is the service")
    void noFlagIsService() {
        assertThat(RunMode.from(new String[0])).isEqualTo(RunMode.SERVICE);
        assertThat(RunMode.from(new String[] {"--server.port=9000", "--REGISTRY_DB_URL=jdbc:x"})).isEqualTo(RunMode.SERVICE);
    }

    @Test
    @DisplayName("the migrate flag selects the migrate mode, among other arguments too, and twice is still one mode")
    void migrateFlag() {
        assertThat(RunMode.from(new String[] {"--elioo.tenant-registry.migrate"})).isEqualTo(RunMode.MIGRATE);
        assertThat(RunMode.from(new String[] {"--spring.profiles.active=x", "--elioo.tenant-registry.migrate", "--y=1"}))
                .isEqualTo(RunMode.MIGRATE);
        assertThat(RunMode.from(new String[] {"--elioo.tenant-registry.migrate", "--elioo.tenant-registry.migrate"}))
                .isEqualTo(RunMode.MIGRATE);
        assertThat(RunMode.MIGRATE.oneShot()).isTrue();
        assertThat(RunMode.MIGRATE.asOwner()).isTrue();
        assertThat(RunMode.SERVICE.oneShot()).isFalse();
        assertThat(RunMode.SERVICE.asOwner()).isFalse();
    }

    @Test
    @DisplayName("a near-miss of the mode flag is a usage error, never a silent service run")
    void nearMissRefused() {
        for (String arg : new String[] {"--elioo.tenant-registry.migrate=true", "--elioo.tenant-registry.migrat",
            "--elioo.tenant-registry.run-mode=MIGRATE", "--elioo.tenant-registry.run-mode"}) {
            assertThatThrownBy(() -> RunMode.from(new String[] {arg})).as(arg)
                    .isInstanceOf(UsageException.class)
                    .hasMessageContaining(arg.substring(0, arg.contains("=") ? arg.indexOf('=') : arg.length()));
        }
    }

    @Test
    @DisplayName("the service's own valued properties are not mode flags, and their values never reach a message")
    void valuedPropertiesPass() {
        assertThat(RunMode.from(new String[] {"--elioo.tenant-registry.step-poll=1s", "--elioo.tenant-registry.base-domain=x.test"}))
                .isEqualTo(RunMode.SERVICE);
        assertThatThrownBy(() -> RunMode.from(new String[] {"--elioo.tenant-registry.migrate=hunter2"}))
                .hasMessageNotContaining("hunter2");
    }
}
