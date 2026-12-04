package {{root}}.core.security;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code elioo.security.*} (GUIDE §6). The issuer and audiences of a JWT are Spring Boot's own
 * properties: {@code spring.security.oauth2.resourceserver.jwt.issuer-uri} and {@code .audiences}.
 *
 * @param mode           trust-gateway, standard (default) or strict
 * @param identityHeader the header trust-gateway mode reads
 * @param rolesClaim     where the JWT holds the caller's roles: a claim name ({@code roles}, the default) or a
 *                       dotted path ({@code realm_access.roles}); matched regardless of case. Every dot
 *                       separates two names, so a claim whose own name holds a dot (a URL-style name
 *                       such as {@code https://example.org/roles}) is read as a path and cannot be named
 * @param roles          every role segment this service's routes use ({@code /api/v<n>/<service>/<role>/…}),
 *                       lower case; each needs the matching role ({@code patient} needs {@code PATIENT}).
 *                       {@code public} is reserved: its routes need no token (accepted: P20)
 * @param rolesHeader    the header trust-gateway mode reads the caller's roles from, comma-separated
 */
@ConfigurationProperties("elioo.security")
public record SecurityProperties(
        @DefaultValue("STANDARD") SecurityMode mode,
        @DefaultValue("x-identity") String identityHeader,
        @DefaultValue("roles") String rolesClaim,
        @DefaultValue List<String> roles,
        @DefaultValue("x-roles") String rolesHeader) {

    /** The role segment whose routes need no token. */
    public static final String PUBLIC_SEGMENT = "public";

    private static final Pattern ROLE = Pattern.compile("[a-z0-9-]+");
    private static final Pattern CLAIM_PATH = Pattern.compile("[^.\\s]+(\\.[^.\\s]+)*");

    public SecurityProperties {
        if (rolesClaim == null || !CLAIM_PATH.matcher(rolesClaim).matches()) {
            throw new IllegalArgumentException("elioo.security.roles-claim: '" + rolesClaim
                    + "' is not a claim path (names separated by dots)");
        }
        roles = roles == null ? List.of() : roles.stream().map(String::strip).filter(role -> !role.isEmpty()).distinct().toList();
        for (String role : roles) {
            if (!ROLE.matcher(role).matches() || PUBLIC_SEGMENT.equals(role)) {
                throw new IllegalArgumentException("elioo.security.roles: '" + role
                        + "' is not a role segment (lower-case letters, digits and dashes; 'public' is reserved)");
            }
        }
    }

    /** The authority a role segment needs: {@code doctor} → {@code DOCTOR} (Spring adds {@code ROLE_}). */
    public static String authorityOf(String role) {
        return role.toUpperCase(Locale.ROOT);
    }
}
