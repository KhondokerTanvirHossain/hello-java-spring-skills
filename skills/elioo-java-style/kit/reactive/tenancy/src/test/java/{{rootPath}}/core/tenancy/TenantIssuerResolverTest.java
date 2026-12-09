package {{root}}.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import {{root}}.core.security.CodedAuthenticationException;
import {{root}}.core.security.KitJwtConverter;
import {{root}}.core.security.SecurityProperties;
import {{root}}.core.validation.ErrorCode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;

import reactor.core.publisher.Mono;

/**
 * The issuer decision, before any key is fetched (P51, R3): a trusted issuer gets one cached decoder from the factory,
 * a pending one is answered {@code TENANT_NOT_READY} with no decoder built, any other is an invalid issuer (401).
 */
@DisplayName("TenantIssuerResolver")
class TenantIssuerResolverTest {

    private static final String SHARED = "https://id.example.org/shared";
    private static final String BASE = "https://id.example.org/realms/";

    private final TenantDirectory directory = new TenantDirectory();
    private final List<String> built = new ArrayList<>();
    private final ReactiveJwtDecoderFactory<String> factory = issuer -> {
        built.add(issuer);
        return token -> Mono.just(Jwt.withTokenValue(token).header("alg", "none").issuer(issuer).subject("user-a").build());
    };
    private final TenantIssuerResolver resolver = new TenantIssuerResolver(
            new TenantIssuers(directory, new TenancyProperties(true, "meds", null, null, null, null, BASE, null, null, null), SHARED),
            factory, new KitJwtConverter(new SecurityProperties(null, null, "roles", null, null, null), true));

    private void realm(String id, String status, String realm) {
        directory.apply(id, """
                {"id": "%s", "status": "%s", "modes": ["realm"],
                 "identity": {"realm": "%s", "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"meds": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(id, status, realm, id));
    }

    private Authentication authenticate(String issuer) {
        return authenticate(resolver, new PlainJWT(new JWTClaimsSet.Builder().issuer(issuer).subject("user-a").build()).serialize());
    }

    private static Authentication authenticate(TenantIssuerResolver using, String token) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/").build());
        return using.resolve(exchange).flatMap(manager -> manager.authenticate(new BearerTokenAuthenticationToken(token))).block();
    }

    @Test
    @DisplayName("a trusted issuer is authenticated by a decoder the factory builds once")
    void trustedIssuerGetsOneCachedDecoder() {
        realm("alpha", "active", "t-alpha");

        assertThat(authenticate(BASE + "t-alpha")).isInstanceOf(JwtAuthenticationToken.class);
        assertThat(authenticate(BASE + "t-alpha")).isInstanceOf(JwtAuthenticationToken.class);
        assertThat(authenticate(SHARED)).isInstanceOf(JwtAuthenticationToken.class);

        assertThat(built).containsExactly(BASE + "t-alpha", SHARED);
    }

    @Test
    @DisplayName("a pending issuer is TENANT_NOT_READY and no decoder is built")
    void pendingIssuerIsNotReadyAndBuildsNothing() {
        assertThatThrownBy(() -> authenticate(BASE + "t-zeta"))
                .isInstanceOfSatisfying(CodedAuthenticationException.class,
                        refused -> assertThat(refused.errorCode()).isEqualTo(ErrorCode.TENANT_NOT_READY));
        assertThat(built).isEmpty();
    }

    @Test
    @DisplayName("a removed realm, an issuer outside the base and a token with no issuer are invalid, and no decoder is built")
    void otherIssuersAreInvalid() {
        realm("gone", "removed", "t-gone");

        for (String issuer : new String[] {BASE + "t-gone", "https://elsewhere.example.org/realms/t-alpha", BASE + "a/b"}) {
            assertThatThrownBy(() -> authenticate(issuer)).as(issuer).isInstanceOf(InvalidBearerTokenException.class);
        }
        assertThat(built).isEmpty();
    }

    @Test
    @DisplayName("a realm removed after its decoder was built is refused from then on")
    void removalWinsOverTheCache() {
        realm("alpha", "active", "t-alpha");
        authenticate(BASE + "t-alpha");

        directory.apply("alpha", """
                {"id": "alpha", "status": "removed", "modes": ["realm"],
                 "identity": {"realm": "t-alpha", "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"meds": {"database": "shared-1", "schema": "t_alpha"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-09T09:00:00Z"}
                """);

        assertThatThrownBy(() -> authenticate(BASE + "t-alpha")).isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test
    @DisplayName("an issuer that cannot be reached is a service error (503), and the next request tries again")
    void unreachableIssuerIsServiceError() throws Exception {
        realm("alpha", "active", "t-alpha");
        List<String> asked = new ArrayList<>();
        ReactiveJwtDecoderFactory<String> unreachable = issuer -> {
            asked.add(issuer);
            return NimbusReactiveJwtDecoder.withIssuerLocation(issuer).build();
        };
        TenantIssuerResolver real = new TenantIssuerResolver(
                new TenantIssuers(directory, new TenancyProperties(true, "meds", null, null, null, null, "http://127.0.0.1:1/realms/", null, null, null), SHARED),
                unreachable, new KitJwtConverter(new SecurityProperties(null, null, "roles", null, null, null), true));
        String token = signedToken("http://127.0.0.1:1/realms/t-alpha");

        assertThatThrownBy(() -> authenticate(real, token)).isInstanceOf(AuthenticationServiceException.class);
        assertThatThrownBy(() -> authenticate(real, token)).isInstanceOf(AuthenticationServiceException.class);

        assertThat(asked).as("no broken decoder is kept").hasSize(1);
    }

    private static String signedToken(String issuer) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256),
                new JWTClaimsSet.Builder().issuer(issuer).subject("user-a").build());
        jwt.sign(new RSASSASigner((RSAPrivateKey) generator.generateKeyPair().getPrivate()));
        return jwt.serialize();
    }
}
