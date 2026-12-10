package com.elioo.appointment.integration.security;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;

/**
 * Integration tests verify tokens with {@link TestJwts}' public key instead of fetching an issuer's
 * keys: signature, expiry, issuer and audience are checked as in production. The issuer is
 * {@link TestJwts#ISSUER} or one of its realms ({@link TestJwts#tenantToken}, P51). The production path,
 * Boot's own decoder, is proved by {@code JwtValidationIntegrationTest}. A test that needs the real
 * issuer-based decoder sets {@code elioo.test.real-decoder=true}.
 */
@TestConfiguration
@ConditionalOnProperty(name = "elioo.test.real-decoder", havingValue = "false", matchIfMissing = true)
public class TestSecurityConfig {

    @Bean
    @Primary
    public ReactiveJwtDecoder testJwtDecoder() {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withPublicKey(TestJwts.publicKey()).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefault(),
                new JwtClaimValidator<Object>(JwtClaimNames.ISS, issuer -> TestJwts.isTestIssuer(issuer)),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        audiences -> audiences != null && audiences.contains(TestJwts.AUDIENCE))));
        return decoder;
    }

    /**
     * The decoder of each issuer a tenancy service resolves (P51): the test key, the same validators, and an {@code iss} that
     * equals the issuer the token was resolved for. Unused without tenancy (and without {@code elioo.tenancy.issuer-base}).
     */
    @Bean
    @Primary
    public ReactiveJwtDecoderFactory<String> testIssuerDecoders() {
        return issuer -> {
            NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withPublicKey(TestJwts.publicKey()).build();
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    JwtValidators.createDefault(),
                    new JwtClaimValidator<Object>(JwtClaimNames.ISS, claim -> issuer.equals(String.valueOf(claim))),
                    new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                            audiences -> audiences != null && audiences.contains(TestJwts.AUDIENCE))));
            return decoder;
        };
    }
}
