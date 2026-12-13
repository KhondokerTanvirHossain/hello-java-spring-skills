package com.elioo.audit.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.UsageException;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.console.ConsoleAuditor;

import lombok.extern.slf4j.Slf4j;

/**
 * The verify run mode (GUIDE §17), for a system without the console: {@code --elioo.audit.verify} with the required
 * {@code --elioo.audit.operator}, and optionally {@code --elioo.audit.out=<file>}. Every stream's hash chain is
 * checked against the database and the signed digests ({@link ChainVerifier#verifyAll}); the report is text, one line
 * per stream, naming the first broken row, written to the file (atomically) or, without {@code --elioo.audit.out}, to
 * stdout, where it is the only thing: a run mode's logs go to stderr. The run is recorded in the {@code console}
 * stream before it starts. Exit 0 intact, 1 a problem found or the run failed, 2 usage error.
 */
@Component
@ConditionalOnProperty(name = AuditApplication.RUN_MODE_PROPERTY, havingValue = "VERIFY")
@Slf4j
class VerifyRun implements RunModeRunner {

    private final ChainVerifier verifier;
    private final ConsoleAuditor auditor;
    private final PrintStream stdout;

    @Autowired
    VerifyRun(ChainVerifier verifier, ConsoleAuditor auditor) {
        this(verifier, auditor, RunOutput.stdout());
    }

    VerifyRun(ChainVerifier verifier, ConsoleAuditor auditor, PrintStream stdout) {
        this.verifier = verifier;
        this.auditor = auditor;
        this.stdout = stdout;
    }

    @Override
    public RunMode mode() {
        return RunMode.VERIFY;
    }

    @Override
    public int run(ApplicationArguments arguments) throws IOException {
        String operator;
        Path target = null;
        try {
            operator = RunOptions.operator(arguments);
            String out = RunOptions.single(arguments, RunOptions.OUT);
            if (out != null) {
                target = RunOptions.target(out);
            }
        } catch (UsageException e) {
            log.error("Usage error: {}", e.describe());
            return AuditApplication.USAGE_ERROR;
        }
        auditor.record(ConsoleAuditor.Action.VERIFY, operator, List.of(), null, Map.of("scope", "all"));

        VerificationReport report = verifier.verifyAll();
        String text = text(report);
        if (target == null) {
            stdout.print(text);
            stdout.flush();
        } else {
            RunOptions.writeAtomically(target, (Writer writer) -> writer.write(text));
        }
        log.info("Verification done: intact={}, {} streams", report.intact(), report.streams().size());
        return report.intact() ? 0 : 1;
    }

    /**
     * {@code audit verification: INTACT at <instant>} ({@code NO PROBLEM, n REMOVED} when streams were removed with their
     * tenant, {@code PROBLEM FOUND} when one is broken), then {@code <stream>: ok, N rows}, {@code <stream>: removed by
     * command <id> at <instant>} (a stream removed with its tenant: no problem, and not intact) or
     * {@code <stream>: BROKEN at seq K, PROBLEM}.
     */
    static String text(VerificationReport report) {
        long removed = report.streams().stream().filter(VerificationReport.StreamResult::removed).count();
        String verdict = !report.intact() ? "PROBLEM FOUND" : removed == 0 ? "INTACT" : "NO PROBLEM, " + removed + " REMOVED";
        StringBuilder text = new StringBuilder("audit verification: ").append(verdict)
                .append(" at ").append(report.checkedAt()).append('\n');
        for (VerificationReport.StreamResult result : report.streams()) {
            text.append(result.stream()).append(": ");
            if (result.intact()) {
                text.append("ok, ").append(result.rowsChecked()).append(" rows");
            } else if (!result.broken()) {
                text.append(result.verdict());
            } else {
                text.append("BROKEN").append(result.firstBrokenSeq() == null ? "" : " at seq " + result.firstBrokenSeq())
                        .append(", ").append(result.problem());
            }
            text.append('\n');
        }
        return text.toString();
    }
}
