package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import com.elioo.appointment.core.security.CodedAuthenticationException;
import com.elioo.appointment.core.security.KitJwtConverter;
import com.elioo.appointment.core.security.SecurityProperties;
import com.elioo.appointment.core.validation.ErrorCode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import reactor.core.publisher.Mono;

/**
 * The issuer decision, before any key is fetched (P51, R3): a trusted issuer gets one cached decoder from the factory,
 * a pending one is answered {@code TENANT_NOT_READY} with no decoder built, any other is an invalid issuer (401). The
 * kit's decoders fetch the shared issuer's keys from Boot's {@code jwk-set-uri} and a realm's from the internal issuer
 * base when those are set, and check the public issuer whatever the key source.
 */
@DisplayName("TenantIssuerResolver")
class TenantIssuerResolverTest {

    private static final String SHARED = "https://id.example.org/shared";
    private static final String BASE = "https://id.example.org/realms/";
    /** A public issuer base no test can reach: keys found from it would fail. */
    private static final String PUBLIC_BASE = "http://public.invalid/realms/";

    private final TenantDirectory directory = new TenantDirectory();
    private final List<String> built = new ArrayList<>();
    private final ReactiveJwtDecoderFactory<String> factory = issuer -> {
        built.add(issuer);
        return token -> Mono.just(Jwt.withTokenValue(token).header("alg", "none").issuer(issuer).subject("user-a").build());
    };
    private final TenantIssuerResolver resolver = new TenantIssuerResolver(
            new TenantIssuers(directory, new TenancyProperties(true, "meds", null, null, null, null, BASE, null, null, null, null), SHARED),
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
                new TenantIssuers(directory, new TenancyProperties(true, "meds", null, null, null, null, "http://127.0.0.1:1/realms/", null, null, null, null), SHARED),
                unreachable, new KitJwtConverter(new SecurityProperties(null, null, "roles", null, null, null), true));
        String token = signedToken("http://127.0.0.1:1/realms/t-alpha");

        assertThatThrownBy(() -> authenticate(real, token)).isInstanceOf(AuthenticationServiceException.class);
        assertThatThrownBy(() -> authenticate(real, token)).isInstanceOf(AuthenticationServiceException.class);

        assertThat(asked).as("no broken decoder is kept").hasSize(1);
    }

    @Test
    @DisplayName("the realm decoder the kit builds checks the service's audience: another audience is refused, its own accepted")
    void realmDecoderRefusesAnotherAudience() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("realm-key").generate();
        HttpServer realm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String issuer = "http://127.0.0.1:" + realm.getAddress().getPort() + "/realms/t-alpha";
        serve(realm, "/realms/t-alpha/.well-known/openid-configuration",
                "{\"issuer\": \"" + issuer + "\", \"jwks_uri\": \"" + issuer + "/jwks\"}");
        serve(realm, "/realms/t-alpha/jwks", new JWKSet(key.toPublicJWK()).toString());
        realm.start();
        try {
            MockEnvironment environment = new MockEnvironment()
                    .withProperty("spring.security.oauth2.resourceserver.jwt.audiences", "elioo-test");
            ReactiveJwtDecoder decoder = new TenantAdmissionConfig().tenantIssuerDecoders(properties(BASE, null), environment)
                    .createDecoder(issuer);

            assertThat(decoder.decode(audienceToken(key, issuer, "elioo-test")).block().getAudience()).containsExactly("elioo-test");
            assertThatThrownBy(() -> decoder.decode(audienceToken(key, issuer, "other-service")).block())
                    .isInstanceOf(JwtValidationException.class)
                    .hasMessageContaining("aud");
        } finally {
            realm.stop(0);
        }
    }

    @Test
    @DisplayName("with an internal issuer base, a realm's keys are fetched from it: a token its public issuer minted is accepted")
    void realmKeysComeFromTheInternalBase() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("realm-key").generate();
        HttpServer internal = keyServer("/realms/alpha/protocol/openid-connect/certs", key);
        try {
            realm("alpha", "active", "alpha");
            TenantIssuerResolver real = new TenantIssuerResolver(
                    new TenantIssuers(directory, properties(PUBLIC_BASE, internalBase(internal)), SHARED),
                    new TenantAdmissionConfig().tenantIssuerDecoders(properties(PUBLIC_BASE, internalBase(internal)), audience()),
                    new KitJwtConverter(new SecurityProperties(null, null, "roles", null, null, null), true));

            assertThat(authenticate(real, audienceToken(key, PUBLIC_BASE + "alpha", "elioo-test")))
                    .isInstanceOf(JwtAuthenticationToken.class);
        } finally {
            internal.stop(0);
        }
    }

    @Test
    @DisplayName("keys fetched from the internal base still check the public issuer: a token whose iss is the internal address is refused")
    void internalKeysStillCheckThePublicIssuer() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("realm-key").generate();
        HttpServer internal = keyServer("/realms/alpha/protocol/openid-connect/certs", key);
        try {
            ReactiveJwtDecoder decoder = new TenantAdmissionConfig()
                    .tenantIssuerDecoders(properties(PUBLIC_BASE, internalBase(internal)), audience())
                    .createDecoder(PUBLIC_BASE + "alpha");

            assertThatThrownBy(() -> decoder.decode(audienceToken(key, internalBase(internal) + "alpha", "elioo-test")).block())
                    .isInstanceOf(JwtValidationException.class)
                    .hasMessageContaining("iss");
        } finally {
            internal.stop(0);
        }
    }

    @Test
    @DisplayName("with an issuer base, the shared issuer's keys come from Boot's jwk-set-uri: its token is accepted while its issuer is unreachable")
    void sharedIssuerUsesJwkSetUri() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("shared-key").generate();
        HttpServer keys = keyServer("/jwks", key);
        try {
            String shared = "http://public.invalid/shared";
            MockEnvironment environment = audience()
                    .withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", shared)
                    .withProperty("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                            "http://127.0.0.1:" + keys.getAddress().getPort() + "/jwks");
            TenantIssuerResolver real = new TenantIssuerResolver(
                    new TenantIssuers(directory, properties(PUBLIC_BASE, null), shared),
                    new TenantAdmissionConfig().tenantIssuerDecoders(properties(PUBLIC_BASE, null), environment),
                    new KitJwtConverter(new SecurityProperties(null, null, "roles", null, null, null), true));

            assertThat(authenticate(real, audienceToken(key, shared, "elioo-test"))).isInstanceOf(JwtAuthenticationToken.class);
        } finally {
            keys.stop(0);
        }
    }

    @Test
    @DisplayName("keys from a key-set URL follow Boot's jws-algorithms: an ES256 realm token is accepted through the internal base")
    void internalKeysUseTheConfiguredAlgorithms() throws Exception {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("realm-ec-key").generate();
        HttpServer internal = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serve(internal, "/realms/alpha/protocol/openid-connect/certs", new JWKSet(key.toPublicJWK()).toString());
        internal.start();
        try {
            realm("alpha", "active", "alpha");
            MockEnvironment environment = audience()
                    .withProperty("spring.security.oauth2.resourceserver.jwt.jws-algorithms", "ES256");
            TenantIssuerResolver real = new TenantIssuerResolver(
                    new TenantIssuers(directory, properties(PUBLIC_BASE, internalBase(internal)), SHARED),
                    new TenantAdmissionConfig().tenantIssuerDecoders(properties(PUBLIC_BASE, internalBase(internal)), environment),
                    new KitJwtConverter(new SecurityProperties(null, null, "roles", null, null, null), true));

            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(),
                    new JWTClaimsSet.Builder().issuer(PUBLIC_BASE + "alpha").subject("user-a").audience("elioo-test")
                            .expirationTime(Date.from(Instant.now().plusSeconds(300))).build());
            jwt.sign(new ECDSASigner(key));

            assertThat(authenticate(real, jwt.serialize())).isInstanceOf(JwtAuthenticationToken.class);
        } finally {
            internal.stop(0);
        }
    }

    @Test
    @DisplayName("an unknown jws-algorithms name refuses start-up as the decoders are built, naming the setting, "
            + "not the value")
    void unknownJwsAlgorithmRefusesStartUp() {
        MockEnvironment environment = audience()
                .withProperty("spring.security.oauth2.resourceserver.jwt.jws-algorithms", "RS256,XS999");

        assertThatThrownBy(() -> new TenantAdmissionConfig()
                .tenantIssuerDecoders(properties(PUBLIC_BASE, null), environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.security.oauth2.resourceserver.jwt.jws-algorithms")
                .hasMessageNotContaining("XS999");
    }

    /** Tenancy settings with the issuer base and, when not null, the internal issuer base. */
    private static TenancyProperties properties(String issuerBase, String internalIssuerBase) {
        return new TenancyProperties(true, "meds", null, null, null, null, issuerBase, internalIssuerBase, null, null, null);
    }

    private static MockEnvironment audience() {
        return new MockEnvironment().withProperty("spring.security.oauth2.resourceserver.jwt.audiences", "elioo-test");
    }

    /** A started loopback server that serves the key's public JWK set at the path. */
    private static HttpServer keyServer(String path, RSAKey key) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serve(server, path, new JWKSet(key.toPublicJWK()).toString());
        server.start();
        return server;
    }

    private static String internalBase(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/realms/";
    }

    /** A local issuer's document: the realm's discovery and keys, on the loopback, never the network. */
    private static void serve(HttpServer server, String path, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    private static String audienceToken(RSAKey key, String issuer, String audience) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(issuer).subject("user-a").audience(audience)
                        .expirationTime(Date.from(Instant.now().plusSeconds(300))).build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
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
