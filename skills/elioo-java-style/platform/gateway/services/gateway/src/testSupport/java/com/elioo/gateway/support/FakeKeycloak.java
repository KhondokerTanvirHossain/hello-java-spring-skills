package com.elioo.gateway.support;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * A Keycloak played by WireMock, shared by the unit and integration suites: an RSA key (more can be
 * added to play a rotation), its key set at the realm's certs path, and a signer for access tokens.
 * Tokens carry both audiences the real overlay puts in (the system's and the gateway client's).
 * For web sign-in it also plays the code exchange ({@link #stubSignIn}) and signs ID tokens.
 */
public final class FakeKeycloak {

    public static final String REALM = "demo";
    public static final String CERTS_PATH = "/realms/" + REALM + "/protocol/openid-connect/certs";
    public static final String INTROSPECT_PATH = "/realms/" + REALM + "/protocol/openid-connect/token/introspect";
    public static final String TOKEN_PATH = "/realms/" + REALM + "/protocol/openid-connect/token";
    public static final String USERINFO_PATH = "/realms/" + REALM + "/protocol/openid-connect/userinfo";
    public static final String SYSTEM_AUDIENCE = "demo-api";
    public static final String GATEWAY_CLIENT_ID = "demo-gateway";

    private final WireMockServer server;
    private final String issuer;
    private final String realm;
    private final List<RSAKey> published = new ArrayList<>();
    private RSAKey signingKey;

    public FakeKeycloak(WireMockServer server, String issuer) {
        this(server, issuer, REALM);
    }

    /** A realm other than {@link #REALM}: its own key, key set and introspection paths, and issuer. */
    public FakeKeycloak(WireMockServer server, String issuer, String realm) {
        this.server = server;
        this.issuer = issuer;
        this.realm = realm;
        this.signingKey = newKey();
        published.add(signingKey);
    }

    public String certsPath() {
        return "/realms/" + realm + "/protocol/openid-connect/certs";
    }

    public String introspectPath() {
        return "/realms/" + realm + "/protocol/openid-connect/token/introspect";
    }

    public String tokenPath() {
        return "/realms/" + realm + "/protocol/openid-connect/token";
    }

    public String userInfoPath() {
        return "/realms/" + realm + "/protocol/openid-connect/userinfo";
    }

    /** Stubs the key set with the published keys (call again after {@link #rotate()}). */
    public void publishKeys() {
        server.stubFor(get(urlEqualTo(certsPath())).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody(keySetJson())));
    }

    /** A new signing key, published only once {@link #publishKeys()} is called again. The old key stays. */
    public void rotate() {
        signingKey = newKey();
        published.add(signingKey);
    }

    public String keySetJson() {
        List<com.nimbusds.jose.jwk.JWK> keys = new ArrayList<>();
        published.forEach(k -> keys.add(k.toPublicJWK()));
        return new JWKSet(keys).toString();
    }

    /** A token live for ten minutes. */
    public String signAccessToken(String sub) {
        return signAccessToken(sub, Duration.ofMinutes(10));
    }

    /** A ten-minute token with these extra claims (they replace a standard claim of the same name). */
    public String signAccessToken(String sub, Map<String, Object> claims) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(sub)
                .audience(List.of(SYSTEM_AUDIENCE, GATEWAY_CLIENT_ID))
                .issueTime(Date.from(now.minus(Duration.ofMinutes(5))))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(10))))
                .jwtID(UUID.randomUUID().toString());
        claims.forEach(builder::claim);
        return sign(signingKey, builder.build());
    }

    /** Introspection of exactly {@code token} answers {@code answer} (200, JSON). */
    public void stubIntrospection(String token, Map<String, Object> answer) {
        server.stubFor(post(urlEqualTo(introspectPath())).withRequestBody(containing("token=" + token))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(JSONObjectUtils.toJSONString(answer))));
    }

    /** A token live for {@code validFor} from now (negative: already expired). */
    public String signAccessToken(String sub, Duration validFor) {
        return sign(signingKey, sub, validFor);
    }

    /**
     * An ID token for the gateway's client: the realm's issuer, {@code aud} and {@code azp} the gateway
     * client, and the {@code nonce} the authorization request sent (as sent, already hashed).
     */
    public String signIdToken(String nonce, String sub) {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(sub)
                .audience(GATEWAY_CLIENT_ID)
                .claim("azp", GATEWAY_CLIENT_ID)
                .claim("nonce", nonce)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(5))))
                .jwtID(UUID.randomUUID().toString())
                .build();
        return sign(signingKey, claims);
    }

    /**
     * The code exchange at the token endpoint answers these tokens (a 5-minute access token), and
     * userinfo answers {@code sub}. Publishes the key set, so the ID token can be verified.
     */
    public void stubSignIn(String accessToken, String refreshToken, String idToken, String sub) {
        stubSignIn(accessToken, refreshToken, idToken, sub, 300);
    }

    /**
     * As {@link #stubSignIn(String, String, String, String)}, with the token response's {@code expires_in}:
     * the gateway reads the access token's lifetime from it, not from the token's {@code exp}. Under 60 s,
     * the session's first request on a token route refreshes it.
     */
    public void stubSignIn(String accessToken, String refreshToken, String idToken, String sub, long expiresIn) {
        publishKeys();
        server.stubFor(post(urlEqualTo(tokenPath())).withRequestBody(containing("grant_type=authorization_code"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"" + accessToken + "\",\"token_type\":\"Bearer\","
                                + "\"expires_in\":" + expiresIn + ",\"refresh_token\":\"" + refreshToken + "\","
                                + "\"id_token\":\"" + idToken + "\",\"scope\":\"openid\"}")));
        server.stubFor(get(urlEqualTo(userInfoPath())).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("{\"sub\":\"" + sub + "\"}")));
    }

    /**
     * The refresh grant for {@code refreshToken} answers a new 5-minute access token and a new refresh
     * token (refresh tokens are single-use), after {@code delay}. No ID token, as for a refresh that keeps
     * the signed-in user as it is.
     */
    public void stubRefresh(String refreshToken, String newAccessToken, String newRefreshToken, Duration delay) {
        server.stubFor(post(urlEqualTo(tokenPath())).withRequestBody(containing("grant_type=refresh_token"))
                .withRequestBody(containing("refresh_token=" + refreshToken))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withFixedDelay((int) delay.toMillis())
                        .withBody("{\"access_token\":\"" + newAccessToken + "\",\"token_type\":\"Bearer\","
                                + "\"expires_in\":300,\"refresh_token\":\"" + newRefreshToken + "\","
                                + "\"scope\":\"openid\"}")));
    }

    /** The refresh grant for {@code refreshToken} is refused as Keycloak refuses a spent or ended one, after {@code delay}. */
    public void stubRefreshRejected(String refreshToken, Duration delay) {
        server.stubFor(post(urlEqualTo(tokenPath())).withRequestBody(containing("grant_type=refresh_token"))
                .withRequestBody(containing("refresh_token=" + refreshToken))
                .willReturn(aResponse().withStatus(400).withHeader("Content-Type", "application/json")
                        .withFixedDelay((int) delay.toMillis())
                        .withBody("{\"error\":\"invalid_grant\",\"error_description\":\"Token is not active\"}")));
    }

    /** A token signed by a key that is not and never will be in the key set. */
    public String signWithUnknownKey(String sub) {
        return sign(newKey(), sub, Duration.ofMinutes(10));
    }

    private String sign(RSAKey key, String sub, Duration validFor) {
        Instant now = Instant.now();
        Instant expires = now.plus(validFor);
        Instant issued = expires.isBefore(now.minus(Duration.ofMinutes(5)))
                ? expires.minus(Duration.ofMinutes(5)) : now.minus(Duration.ofMinutes(5));
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(sub)
                .audience(List.of(SYSTEM_AUDIENCE, GATEWAY_CLIENT_ID))
                .issueTime(Date.from(issued))
                .expirationTime(Date.from(expires))
                .jwtID(UUID.randomUUID().toString())
                .build();
        return sign(key, claims);
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey newKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            return new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey(pair.getPrivate())
                    .keyID(UUID.randomUUID().toString())
                    .build();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
