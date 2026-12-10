package com.elioo.tenants.cli;

import org.springframework.boot.ApplicationArguments;

import com.elioo.tenants.RunMode;

/** The work of one run mode (GUIDE §17); {@link RunModeDispatcher} calls the one for the mode that was asked for. */
public interface RunModeRunner {

    /** The mode this runner does. */
    RunMode mode();

    /**
     * Does the work.
     *
     * @return the process's exit code: 0 when the work is done
     * @throws Exception any failure; the dispatcher logs it and exits with 1
     */
    int run(ApplicationArguments arguments) throws Exception;
}
