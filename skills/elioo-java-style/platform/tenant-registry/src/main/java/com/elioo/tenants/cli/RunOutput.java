package com.elioo.tenants.cli;

import java.io.PrintStream;

/**
 * The one place the command line's own output is reached (GUIDE §17): the usage error printed before Spring and its
 * logging exist. It is for the operator at the terminal, not a log line, so it does not go through the SLF4J logger;
 * everything else logs (to stderr in the migrate run). Holding the stream as a value keeps the Checkstyle rule against
 * {@code System.out/err.print} meaningful everywhere else.
 */
public final class RunOutput {

    private RunOutput() {
    }

    /** Standard error: what is said before logging starts. */
    public static PrintStream stderr() {
        return System.err;
    }
}
