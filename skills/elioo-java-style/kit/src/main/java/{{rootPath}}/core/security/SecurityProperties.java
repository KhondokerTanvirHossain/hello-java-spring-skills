package {{root}}.core.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code elioo.security.*} (GUIDE §6). The issuer and audiences of a JWT are Spring Boot's own
 * properties: {@code spring.security.oauth2.resourceserver.jwt.issuer-uri} and {@code .audiences}.
 *
 * @param mode           trust-gateway, standard (default) or strict
 * @param identityHeader the header trust-gateway mode reads
 * @param rolesClaim     the JWT claim holding the caller's roles
 */
@ConfigurationProperties("elioo.security")
public record SecurityProperties(
        @DefaultValue("STANDARD") SecurityMode mode,
        @DefaultValue("x-identity") String identityHeader,
        @DefaultValue("roles") String rolesClaim) {
}
