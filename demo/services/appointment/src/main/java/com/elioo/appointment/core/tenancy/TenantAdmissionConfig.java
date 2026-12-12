package com.elioo.appointment.core.tenancy;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;

import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.KitJwtConverter;
import com.elioo.appointment.core.security.SecurityChainCustomizer;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.security.SecurityProperties;

/**
 * Puts the tenant admission into the security chain, right after {@link CallerContextFilter}, and, when
 * {@code elioo.tenancy.issuer-base} is set, the realm issuers beside it (P51): the {@code SecurityConfig} finds the
 * {@link TenantIssuerResolver} and verifies each token against its own issuer instead of the one decoder.
 */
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

    /**
     * The decoder of an issuer: its own keys, the default validators with the issuer, and the service's audience
     * ({@code spring.security.oauth2.resourceserver.jwt.audiences}), as Boot's decoder does for the single issuer. The keys
     * come from where {@link TenantIssuers#keySetUri} says: Boot's {@code jwk-set-uri} for the shared issuer, the internal
     * issuer base for a realm (both inside the cluster), accepting Boot's {@code jws-algorithms}; otherwise found from the
     * issuer on first use, with the algorithms its key set names. The token's {@code iss} is checked against the issuer
     * itself whatever the key source. The resolver builds each issuer's decoder once. A test replaces it with a
     * {@code @Primary} bean.
     */
    @Bean
    @ConditionalOnExpression(TenantIssuers.ISSUER_BASE_SET)
    ReactiveJwtDecoderFactory<String> tenantIssuerDecoders(TenancyProperties properties, Environment environment) {
        List<String> audiences = Binder.get(environment)
                .bind("spring.security.oauth2.resourceserver.jwt.audiences", Bindable.listOf(String.class))
                .orElse(List.of());
        String sharedIssuer = environment.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri");
        String sharedKeySetUri = environment.getProperty("spring.security.oauth2.resourceserver.jwt.jwk-set-uri");
        List<SignatureAlgorithm> algorithms = signatureAlgorithms(environment);
        return issuer -> {
            NimbusReactiveJwtDecoder decoder = TenantIssuers.keySetUri(properties, sharedIssuer, sharedKeySetUri, issuer)
                    .map(keys -> {
                        NimbusReactiveJwtDecoder.JwkSetUriReactiveJwtDecoderBuilder builder = NimbusReactiveJwtDecoder.withJwkSetUri(keys);
                        algorithms.forEach(builder::jwsAlgorithm);
                        return builder.build();
                    })
                    .orElseGet(() -> NimbusReactiveJwtDecoder.withIssuerLocation(issuer).build());
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    JwtValidators.createDefaultWithIssuer(issuer),
                    new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                            token -> token != null && token.stream().anyMatch(audiences::contains))));
            return decoder;
        };
    }

    /**
     * The algorithms a decoder built from a key-set URL accepts: Boot's
     * {@code spring.security.oauth2.resourceserver.jwt.jws-algorithms}, RS256 when unset, as Boot's own decoder reads it. A
     * name Spring does not know stops the start, naming the setting.
     */
    private static List<SignatureAlgorithm> signatureAlgorithms(Environment environment) {
        return Binder.get(environment)
                .bind("spring.security.oauth2.resourceserver.jwt.jws-algorithms", Bindable.listOf(String.class))
                .orElse(List.of("RS256")).stream()
                .map(name -> {
                    SignatureAlgorithm algorithm = SignatureAlgorithm.from(name.strip());
                    if (algorithm == null) {
                        throw new IllegalStateException(
                                "spring.security.oauth2.resourceserver.jwt.jws-algorithms names an unknown algorithm");
                    }
                    return algorithm;
                })
                .toList();
    }

    @Bean
    @ConditionalOnExpression(TenantIssuers.ISSUER_BASE_SET)
    TenantIssuerResolver tenantIssuerResolver(TenantIssuers issuers, ReactiveJwtDecoderFactory<String> decoders,
            SecurityProperties security) {
        return new TenantIssuerResolver(issuers, decoders, new KitJwtConverter(security, true));
    }
}
