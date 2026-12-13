package com.elioo.appointment.core.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Every pool size is set on purpose (GUIDE §9 pool rule): the service refuses to start without one. */
@DisplayName("Pool settings check")
class PoolSettingsCheckTest {

    private static final List<String> ALL = List.of(
            "spring.r2dbc.pool.max-size=20",
            "spring.r2dbc.pool.max-acquire-time=3000",
            "elioo.http-client.max-connections=50",
            "elioo.http-client.pending-acquire-max-count=100",
            "elioo.http-client.connect-timeout=2s",
            "elioo.http-client.response-timeout=5s");

    private static String[] allBut(String property) {
        return ALL.stream().filter(line -> !line.startsWith(property + "=")).toArray(String[]::new);
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PoolSettingsCheck.class);

    @ParameterizedTest(name = "{0} missing")
    @ValueSource(strings = {
        "spring.r2dbc.pool.max-size",
        "spring.r2dbc.pool.max-acquire-time",
        "elioo.http-client.max-connections",
        "elioo.http-client.pending-acquire-max-count",
        "elioo.http-client.connect-timeout",
        "elioo.http-client.response-timeout"
    })
    @DisplayName("one pool setting missing refuses to start, naming it")
    void missingSettingRefusesToStart(String property) {
        runner.withPropertyValues(allBut(property))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Pool setting missing: " + property
                                + " (GUIDE §9: every pool size is set on purpose)"));
    }

    @Test
    @DisplayName("all six set: the service starts")
    void allSetStarts() {
        runner.withPropertyValues(ALL.toArray(String[]::new))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("a setting present but blank (an empty environment variable) is missing too")
    void blankSettingIsMissing() {
        String[] values = allBut("elioo.http-client.max-connections");
        runner.withPropertyValues(values)
                .withPropertyValues("elioo.http-client.max-connections=")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure()
                        .hasMessageContaining("Pool setting missing: elioo.http-client.max-connections"));
    }

    @Test
    @DisplayName("the check runs before the HTTP client binds its properties: the failure names the pool rule")
    void checkRunsBeforeBinding() {
        runner.withUserConfiguration(HttpClientConfig.class)
                .withPropertyValues(allBut("elioo.http-client.max-connections"))
                .run(context -> assertThat(context).hasFailed()
                        .getFailure()
                        .hasMessageContaining("Pool setting missing: elioo.http-client.max-connections"));
    }
}
