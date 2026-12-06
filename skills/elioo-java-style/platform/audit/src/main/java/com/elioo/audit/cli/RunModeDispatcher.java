package com.elioo.audit.cli;

import java.util.List;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs the {@link RunModeRunner} of a one-shot run and gives its code as the process's exit code. A
 * service run does nothing here. A mode with no runner, or a runner that fails, exits non-zero: a
 * scheduled job that did nothing must never look as if it succeeded.
 */
@Component
@Slf4j
class RunModeDispatcher implements ApplicationRunner, ExitCodeGenerator {

    private static final int FAILED = 1;

    private final RunMode mode;
    private final List<RunModeRunner> runners;
    private int exitCode;

    RunModeDispatcher(Environment environment, List<RunModeRunner> runners) {
        this.mode = RunMode.valueOf(environment.getProperty(AuditApplication.RUN_MODE_PROPERTY, RunMode.SERVICE.name()));
        this.runners = runners;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        if (!mode.oneShot()) {
            return;
        }
        RunModeRunner runner = runners.stream().filter(candidate -> candidate.mode() == mode).findFirst().orElse(null);
        if (runner == null) {
            log.error("No runner for run mode {}", mode);
            exitCode = FAILED;
            return;
        }
        try {
            exitCode = runner.run(arguments);
        } catch (Exception e) {
            log.error("Run mode {} failed", mode, e);
            exitCode = FAILED;
        }
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
