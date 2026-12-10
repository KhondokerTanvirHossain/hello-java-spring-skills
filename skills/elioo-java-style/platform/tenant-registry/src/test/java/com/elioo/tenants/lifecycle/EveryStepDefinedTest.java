package com.elioo.tenants.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.tenant.Tenant;

@DisplayName("LifecycleRunner.requireEveryStep")
class EveryStepDefinedTest {

    private static LifecycleStep step(Process process, String name) {
        return new LifecycleStep() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Process process() {
                return process;
            }

            @Override
            public StepResult run(Tenant tenant, StepRun run) {
                return new StepResult.Done(null);
            }
        };
    }

    private static List<LifecycleStep> all() {
        List<LifecycleStep> steps = new ArrayList<>();
        for (Process process : Process.values()) {
            Processes.of(process).forEach(name -> steps.add(step(process, name)));
        }
        return steps;
    }

    @Test
    @DisplayName("passes when every step of both processes has a bean")
    void passes() {
        LifecycleRunner runner = new LifecycleRunner(null, null, all(), Clock.systemUTC());

        assertThatCode(runner::requireEveryStep).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("fails naming each step that has none, with its process")
    void failsNamingTheMissingStep() {
        List<LifecycleStep> steps = all();
        steps.removeIf(s -> s.process() == Process.OFFBOARD && s.name().equals("grace"));
        steps.removeIf(s -> s.process() == Process.PROVISION && s.name().equals("seed-admin"));
        LifecycleRunner runner = new LifecycleRunner(null, null, steps, Clock.systemUTC());

        assertThatThrownBy(runner::requireEveryStep).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("offboard/grace").hasMessageContaining("provision/seed-admin");
        assertThat(Processes.OFFBOARD).contains("grace");
    }
}
