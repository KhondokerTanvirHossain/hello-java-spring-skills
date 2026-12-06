package com.elioo.audit.cli;

import java.io.PrintStream;

/**
 * The one place the command line's own output is reached (GUIDE §17): the usage line printed before Spring and
 * its logging exist, and a verify report on stdout. These are results for the operator at the terminal, not log
 * lines, so they do not go through the SLF4J logger; everything else logs (to stderr in a run mode). Holding the
 * streams as values keeps the Checkstyle rule against {@code System.out/err.print} meaningful everywhere else.
 */
public final class RunOutput {

    private RunOutput() {
    }

    /** Standard output: a run's result, and nothing else (logs of a run mode go to stderr). */
    public static PrintStream stdout() {
        return System.out;
    }

    /** Standard error: what is said before logging starts. */
    public static PrintStream stderr() {
        return System.err;
    }
}
