package com.elioo.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RunMode")
class RunModeTest {

    @Test
    @DisplayName("no flag is the service")
    void noFlagIsTheService() {
        assertThat(RunMode.from(new String[0])).isEqualTo(RunMode.SERVICE);
        assertThat(RunMode.from(new String[] {"--server.port=9000", "--AUDIT_DB_URL=jdbc:x"})).isEqualTo(RunMode.SERVICE);
    }

    @Test
    @DisplayName("each flag selects its mode")
    void eachFlagSelectsItsMode() {
        assertThat(RunMode.from(new String[] {"--elioo.audit.migrate"})).isEqualTo(RunMode.MIGRATE);
        assertThat(RunMode.from(new String[] {"--elioo.audit.retention-run"})).isEqualTo(RunMode.RETENTION);
        assertThat(RunMode.from(new String[] {"--elioo.audit.export=/tmp/out.csv"})).isEqualTo(RunMode.EXPORT);
        assertThat(RunMode.from(new String[] {"--elioo.audit.verify"})).isEqualTo(RunMode.VERIFY);
    }

    @Test
    @DisplayName("a mode flag among other arguments still selects it")
    void aFlagAmongOtherArguments() {
        assertThat(RunMode.from(new String[] {"--spring.profiles.active=x", "--elioo.audit.verify", "--y=1"}))
                .isEqualTo(RunMode.VERIFY);
    }

    @Test
    @DisplayName("two flags at once are refused")
    void twoFlagsAtOnceAreRefused() {
        assertThatThrownBy(() -> RunMode.from(new String[] {"--elioo.audit.migrate", "--elioo.audit.verify"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RunMode.from(new String[] {"--elioo.audit.retention-run", "--elioo.audit.export=x"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the same flag twice is still one mode")
    void theSameFlagTwice() {
        assertThat(RunMode.from(new String[] {"--elioo.audit.migrate", "--elioo.audit.migrate"}))
                .isEqualTo(RunMode.MIGRATE);
    }

    @Test
    @DisplayName("a near-miss of a mode flag is a usage error, never a silent service run")
    void nearMissesAreRefused() {
        for (String arg : new String[] {"--elioo.audit.migrate=true", "--elioo.audit.retention", "--elioo.audit.verify=true",
            "--elioo.audit.retention-run=true", "--elioo.audit.export", "--elioo.audit.run-mode=EXPORT",
            "--elioo.audit.migrat"}) {
            assertThatThrownBy(() -> RunMode.from(new String[] {arg})).as(arg)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(arg.substring(0, arg.contains("=") ? arg.indexOf('=') : arg.length()));
        }
    }

    @Test
    @DisplayName("the audit service's own valued properties are not mode flags")
    void valuedPropertiesPass() {
        assertThat(RunMode.from(new String[] {"--elioo.audit.retention=7y", "--elioo.audit.topics=a.audit.v1"}))
                .isEqualTo(RunMode.SERVICE);
        assertThat(RunMode.from(new String[] {"--elioo.audit.export=subject:x", "--elioo.audit.operator=ann",
            "--elioo.audit.out=/tmp/x.csv", "--elioo.audit.from=2026-01-01", "--elioo.audit.to=2026-02-01"}))
                .isEqualTo(RunMode.EXPORT);
    }
}
