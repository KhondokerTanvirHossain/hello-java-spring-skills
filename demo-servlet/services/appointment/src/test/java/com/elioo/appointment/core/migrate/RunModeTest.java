package com.elioo.appointment.core.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * A run mode is read one way (P51, R21): the beans a normal run starts ({@link NotMigrating}), the migrate and export
 * runs' beans, and {@link MigrateModeEnvironment} all agree on every value. A blank value is a normal run, with its
 * scheduled work; a value with a quote in it is a value like any other, never a failed start.
 */
@DisplayName("RunMode")
class RunModeTest {

    /** A bean of each kind of run. */
    @Configuration(proxyBeanMethods = false)
    static class Runs {

        @Bean
        @NotMigrating
        String normal() {
            return "normal";
        }

        @Bean
        @Conditional(RunMode.Migrate.class)
        String migrate() {
            return "migrate";
        }

        @Bean
        @Conditional(RunMode.Export.class)
        String export() {
            return "export";
        }
    }

    /** A context of {@link Runs} with {@code key} set to {@code value} exactly (property pairs would be trimmed). */
    private static ApplicationContextRunner with(String key, String value) {
        return new ApplicationContextRunner().withUserConfiguration(Runs.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("run", Map.of(key, value))));
    }

    /** Whether {@link MigrateModeEnvironment} turns the run into one that only migrates or exports. */
    private static boolean switchedOff(String key, String value) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("service", Map.of(key, value)));
        new MigrateModeEnvironment().postProcessEnvironment(environment, new SpringApplication());
        return environment.getPropertySources().contains(MigrateModeEnvironment.SOURCE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    @DisplayName("a blank elioo.migrate or elioo.export is a normal run: its scheduled work starts, as the environment says")
    void blankIsANormalRun(String value) {
        for (String key : new String[] {"elioo.migrate", "elioo.export"}) {
            with(key, value).run(context -> assertThat(context).hasNotFailed()
                    .hasBean("normal").doesNotHaveBean("migrate").doesNotHaveBean("export"));
            assertThat(switchedOff(key, value)).as(key).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"deploy", " watch ", "it's", "x' or 'a"})
    @DisplayName("any other elioo.migrate is a migrate run, quote or not, as the environment says")
    void aValueIsAMigrateRun(String value) {
        with("elioo.migrate", value).run(context -> assertThat(context).hasNotFailed()
                .hasBean("migrate").doesNotHaveBean("normal").doesNotHaveBean("export"));
        assertThat(switchedOff("elioo.migrate", value)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"alpha", "o'brien"})
    @DisplayName("any other elioo.export is an export run, quote or not, as the environment says")
    void aValueIsAnExportRun(String value) {
        with("elioo.export", value).run(context -> assertThat(context).hasNotFailed()
                .hasBean("export").doesNotHaveBean("normal").doesNotHaveBean("migrate"));
        assertThat(switchedOff("elioo.export", value)).isTrue();
    }
}
