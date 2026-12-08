package {{root}}.core.tenancy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import {{root}}.core.security.CallerContextFilter;
import {{root}}.core.security.SecurityChainCustomizer;
import {{root}}.core.security.SecurityErrorWriter;
import {{root}}.core.security.SecurityProperties;

/** Puts the tenant admission into the security chain, right after {@link CallerContextFilter} (P51). */
@Configuration
@ConditionalOnProperty("elioo.tenancy.enabled")
class TenantAdmissionConfig {

    @Bean
    SecurityChainCustomizer tenantAdmissionChain(TenantAdmission admission, TenancyProperties properties,
            SecurityProperties security, SecurityErrorWriter errorWriter) {
        return http -> http.addFilterAfter(new TenantAdmissionFilter(admission, properties, security, errorWriter),
                CallerContextFilter.class);
    }
}
