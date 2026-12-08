package {{root}}.core.tenancy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The tenancy layer's wiring (P51): present only with {@code elioo.tenancy.enabled=true}. Later tasks add beans here. */
@Configuration
@ConditionalOnProperty("elioo.tenancy.enabled")
@EnableConfigurationProperties(TenancyProperties.class)
public class TenancyConfig {

    @Bean
    TenantRoutes tenantRoutes(TenancyProperties properties) {
        return new TenantRoutes(properties);
    }
}
