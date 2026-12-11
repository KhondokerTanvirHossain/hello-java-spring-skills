package com.elioo.flags.config;

import java.time.Duration;
import java.util.Collections;
import java.util.List;

import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.flags-server.*} (P47, §5.8), set in {@code application.properties} from the
 * environment. The server refuses to start with a token list it cannot trust; no message and no
 * {@link #toString()} ever shows a token or the bootstrap password.
 *
 * @param readTokens     the tokens a service reads its flags with ({@code FLAGS_READ_TOKENS}): one,
 *                       or two while one rotates; each at least {@value #MIN_TOKEN_LENGTH} characters
 * @param registerTokens the tokens a service registers its flags with ({@code FLAGS_REGISTER_TOKENS}),
 *                       under the same rules, and never one of the read tokens
 * @param tenantTokens   the tokens the tenant registry calls {@code /flags/tenants/**} with
 *                       ({@code FLAGS_TENANT_TOKENS}): none (then that API answers 401 to everyone), one, or
 *                       two while one rotates; each at least {@value #MIN_TOKEN_LENGTH} characters, and never a
 *                       read or register token
 * @param bootstrapAdmin the first account, created on first start when no account exists
 * @param staleAfter     how long a flag may go unregistered before it is listed as stale
 */
@ConfigurationProperties("elioo.flags-server")
@Validated
public record FlagsServerProperties(List<String> readTokens, List<String> registerTokens,
        List<String> tenantTokens, BootstrapAdmin bootstrapAdmin, @NotNull Duration staleAfter) {

    /** The shortest token accepted: 32 characters, so a token cannot be guessed. */
    public static final int MIN_TOKEN_LENGTH = 32;

    private static final int MAX_TOKENS = 2;
    private static final String MASK = "***";

    @ConstructorBinding
    public FlagsServerProperties {
        readTokens = tokens("elioo.flags-server.read-tokens", readTokens);
        registerTokens = tokens("elioo.flags-server.register-tokens", registerTokens);
        if (!Collections.disjoint(readTokens, registerTokens)) {
            throw new IllegalArgumentException("elioo.flags-server.read-tokens and elioo.flags-server.register-tokens "
                    + "share a token; a read token must never register");
        }
        tenantTokens = tenantTokens == null || tenantTokens.isEmpty() ? List.of()
                : tokens("elioo.flags-server.tenant-tokens", tenantTokens);
        if (!Collections.disjoint(tenantTokens, readTokens) || !Collections.disjoint(tenantTokens, registerTokens)) {
            throw new IllegalArgumentException("elioo.flags-server.tenant-tokens shares a token with "
                    + "elioo.flags-server.read-tokens or elioo.flags-server.register-tokens; a tenant token must "
                    + "never read or register");
        }
    }

    /** Without tenant tokens: the server as it was before the tenant registry. */
    public FlagsServerProperties(List<String> readTokens, List<String> registerTokens,
            BootstrapAdmin bootstrapAdmin, Duration staleAfter) {
        this(readTokens, registerTokens, List.of(), bootstrapAdmin, staleAfter);
    }

    private static List<String> tokens(String property, List<String> tokens) {
        if (tokens == null || tokens.isEmpty() || tokens.size() > MAX_TOKENS) {
            throw new IllegalArgumentException(property + " needs one or two tokens, comma-separated; it has "
                    + (tokens == null ? 0 : tokens.size()));
        }
        List<String> stripped = tokens.stream().map(token -> token == null ? "" : token.strip()).toList();
        for (String token : stripped) {
            if (token.length() < MIN_TOKEN_LENGTH) {
                throw new IllegalArgumentException(property + " holds a blank token or one shorter than "
                        + MIN_TOKEN_LENGTH + " characters");
            }
        }
        return stripped;
    }

    @Override
    public String toString() {
        return "FlagsServerProperties[readTokens=" + masked(readTokens) + ", registerTokens=" + masked(registerTokens)
                + ", tenantTokens=" + masked(tenantTokens) + ", bootstrapAdmin=" + bootstrapAdmin + ", staleAfter=" + staleAfter + "]";
    }

    private static List<String> masked(List<String> tokens) {
        return tokens.stream().map(token -> MASK).toList();
    }

    /**
     * The first account ({@code FLAGS_BOOTSTRAP_ADMIN_USERNAME}, {@code FLAGS_BOOTSTRAP_ADMIN_PASSWORD}).
     * Its password is temporary: it must be changed at the first sign-in.
     *
     * @param username the account's name; blank is none
     * @param password its first password; blank is none. Never shown by {@link #toString()}
     */
    public record BootstrapAdmin(String username, String password) {

        @Override
        public String toString() {
            return "BootstrapAdmin[username=" + username + ", password=" + (password == null || password.isBlank()
                    ? "none" : MASK) + "]";
        }
    }
}
