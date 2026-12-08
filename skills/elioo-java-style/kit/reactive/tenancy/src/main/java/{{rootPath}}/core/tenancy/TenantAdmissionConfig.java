package {{root}}.core.tenancy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;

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
        // Filters of one order keep the order they were added in: this one is added after the caller filter.
        return http -> http.addFilterAfter(new TenantAdmissionFilter(admission, properties, security, errorWriter),
                SecurityWebFiltersOrder.AUTHENTICATION);
    }
}
