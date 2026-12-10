package com.elioo.audit.cli;

import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.UsageException;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.tenant.TenantExport;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The tenant export run mode (T§5.6 step 2, R5), for a system without the registry: {@code
 * --elioo.audit.tenant-export=<slug>} with the required {@code --elioo.audit.operator} and optionally {@code
 * --elioo.audit.out=<file>} (default {@code ./audit-tenant-<slug>-<yyyyMMdd'T'HHmmss'Z'>.zip}). It writes the zip of
 * {@link TenantExport}: the tenant's rows, their verification and a manifest. The run is recorded in the {@code console}
 * stream, with the operator as actor, before anything is read; if that row cannot be written the run fails (exit 1) and
 * writes no file. The file is written whole or not at all, and an existing file is never replaced. Exit 0 done, 1
 * failed, 2 usage error. The log names the tenant and the file, never a row.
 */
@Component
@ConditionalOnProperty(name = AuditApplication.RUN_MODE_PROPERTY, havingValue = "TENANT_EXPORT")
@RequiredArgsConstructor
@Slf4j
class TenantExportRun implements RunModeRunner {

    private static final String TENANT_EXPORT = "elioo.audit.tenant-export";
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final TenantExport export;
    private final ConsoleAuditor auditor;
    private final Clock clock;

    @Override
    public RunMode mode() {
        return RunMode.TENANT_EXPORT;
    }

    @Override
    public int run(ApplicationArguments arguments) {
        String operator;
        String tenant;
        Path target;
        try {
            operator = RunOptions.operator(arguments);
            tenant = RunOptions.single(arguments, TENANT_EXPORT);
            if (tenant == null || !SLUG.matcher(tenant).matches()) {
                throw new UsageException("--" + TENANT_EXPORT + " must be a tenant slug");
            }
            String out = RunOptions.single(arguments, RunOptions.OUT);
            target = RunOptions.target(out != null ? out
                    : "./audit-tenant-" + tenant + "-" + FILE_STAMP.format(clock.instant()) + ".zip");
        } catch (UsageException e) {
            log.error("Usage error: {}", e.describe());
            return AuditApplication.USAGE_ERROR;
        }
        // The row first, outside any transaction (ConsoleAuditor refuses one): no row, no file.
        auditor.record(ConsoleAuditor.Action.EXPORT, operator, List.of(), null, Map.of("tenant", tenant));
        export.exportTo(tenant, target);
        log.info("Tenant export written: tenant={} file={}", tenant, target);
        return 0;
    }
}
