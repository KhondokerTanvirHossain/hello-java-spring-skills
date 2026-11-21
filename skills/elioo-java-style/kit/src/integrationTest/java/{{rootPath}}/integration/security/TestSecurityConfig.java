package {{root}}.integration.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;

/**
 * Integration tests verify tokens with {@link TestJwts}' public key instead of fetching an issuer's
 * keys: signature, expiry and issuer are checked as in production. A test that needs the real
 * issuer-based decoder sets {@code elioo.test.real-decoder=true}.
 */
@TestConfiguration
@ConditionalOnProperty(name = "elioo.test.real-decoder", havingValue = "false", matchIfMissing = true)
public class TestSecurityConfig {

    @Bean
    @Primary
    public ReactiveJwtDecoder testJwtDecoder() {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withPublicKey(TestJwts.publicKey()).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(TestJwts.ISSUER));
        return decoder;
    }
}
