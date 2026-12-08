package {{root}}.integration.security;

import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * Real signed tokens for integration tests (GUIDE §6, §11): RS256 with a key made once per run.
 * {@link TestSecurityConfig} verifies them with the public half, so the service's real security
 * chain runs; only the issuer's key is a test one.
 */
public final class TestJwts {

    public static final String ISSUER = "http://test-issuer";
    /** The audience every test token carries; tests configure the service to expect it. */
    public static final String AUDIENCE = "elioo-test";

    private static final RSAKey KEY = newKey();
    private static final RSAKey OTHER_KEY = newKey();

    private TestJwts() {
    }

    /** A valid five-minute token for the subject, with the given roles in the "roles" claim. */
    public static String token(String subject, String... roles) {
        return sign(KEY, ISSUER, AUDIENCE, subject, Instant.now().plusSeconds(300), Map.of("roles", List.of(roles)));
    }

    /** A valid five-minute token for a subject in a tenant (P51): the {@code tenant_id} claim, mode {@code realm}. */
    public static String forTenant(String subject, String tenantId, String... roles) {
        return sign(KEY, ISSUER, AUDIENCE, subject, Instant.now().plusSeconds(300),
                Map.of("roles", List.of(roles), "tenant_id", tenantId, "tenant_mode", "realm"));
    }

    /** A valid five-minute token for a tenant's API client (P51): the {@code tenant_id} claim, mode {@code api-client}. */
    public static String forApiClient(String subject, String tenantId, String... roles) {
        return sign(KEY, ISSUER, AUDIENCE, subject, Instant.now().plusSeconds(300),
                Map.of("roles", List.of(roles), "tenant_id", tenantId, "tenant_mode", "api-client"));
    }

    /** A valid five-minute token for the subject carrying one claim, whatever its shape (a nested object, a string). */
    public static String withClaim(String subject, String claim, Object value) {
        return sign(KEY, ISSUER, AUDIENCE, subject, Instant.now().plusSeconds(300), Map.of(claim, value));
    }

    /** Valid in every way but the audience: a token the issuer minted for another service. */
    public static String forAudience(String subject, String audience) {
        return sign(KEY, ISSUER, audience, subject, Instant.now().plusSeconds(300), Map.of());
    }

    /** Valid in every way but the issuer. */
    public static String fromIssuer(String subject, String issuer) {
        return sign(KEY, issuer, AUDIENCE, subject, Instant.now().plusSeconds(300), Map.of());
    }

    /** The public key as a JWK Set document, as an issuer serves it. */
    public static String jwkSet() {
        return new com.nimbusds.jose.jwk.JWKSet(KEY.toPublicJWK()).toString();
    }

    public static String expired(String subject) {
        return sign(KEY, ISSUER, AUDIENCE, subject, Instant.now().minusSeconds(120), Map.of());
    }

    public static String signedByOtherKey(String subject) {
        return sign(OTHER_KEY, ISSUER, AUDIENCE, subject, Instant.now().plusSeconds(300), Map.of());
    }

    /** A valid signature and expiry, but no subject: nobody to call the caller. */
    public static String withoutSubject() {
        return sign(KEY, ISSUER, AUDIENCE, null, Instant.now().plusSeconds(300), Map.of());
    }

    public static RSAPublicKey publicKey() {
        try {
            return KEY.toRSAPublicKey();
        } catch (JOSEException e) {
            throw new IllegalStateException("test key", e);
        }
    }

    private static String sign(RSAKey key, String issuer, String audience, String subject, Instant expiresAt,
                               Map<String, Object> extraClaims) {
        try {
            JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                    .issuer(issuer)
                    .audience(audience)
                    .subject(subject)
                    .issueTime(Date.from(Instant.now().minusSeconds(600)))
                    .expirationTime(Date.from(expiresAt))
                    .jwtID(UUID.randomUUID().toString());
            extraClaims.forEach(builder::claim);
            JWTClaimsSet claims = builder.build();
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("signing a test token", e);
        }
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException("test key", e);
        }
    }
}
