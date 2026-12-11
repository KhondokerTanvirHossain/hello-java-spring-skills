package com.elioo.audit.tenant;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.config.AuditServiceProperties;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.digest.DigestConfig;
import com.elioo.audit.store.ActivityQueries;
import com.elioo.audit.store.AuditQueries;

import tools.jackson.databind.json.JsonMapper;

/**
 * The tenant export (T§5.6 step 2, R5), where something asks for it: the registry's {@code export} command
 * ({@code elioo.audit.tenancy.enabled}) or the {@code --elioo.audit.tenant-export} run mode, which needs no
 * registry and no destination. Neither: no bean. The destination is the one in
 * {@code elioo.audit.tenancy.export-destination}, its S3 client the digests' ({@link DigestConfig#s3Client}).
 */
@Configuration(proxyBeanMethods = false)
@Conditional(TenantExportConfig.Wanted.class)
public class TenantExportConfig {

    @Bean
    public ExportDestination exportDestination(AuditServiceProperties audit) {
        return ExportDestination.of(audit.tenancy().exportDestination(), () -> DigestConfig.s3Client(audit));
    }

    @Bean
    public TenantExport tenantExport(AuditQueries auditQueries, ActivityQueries activityQueries,
            ChainVerifier chainVerifier, ConsoleAuditor consoleAuditor, ExportDestination exportDestination,
            JsonMapper jsonMapper, Clock clock) {
        return new TenantExport(auditQueries, activityQueries, chainVerifier, consoleAuditor, exportDestination,
                jsonMapper, clock);
    }

    /** The registry's commands are on, or this is the tenant-export run. */
    static final class Wanted extends AnyNestedCondition {

        Wanted() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(name = "elioo.audit.tenancy.enabled", havingValue = "true")
        static class Commands {
        }

        @ConditionalOnProperty(name = AuditApplication.RUN_MODE_PROPERTY, havingValue = "TENANT_EXPORT")
        static class Run {
        }
    }
}
