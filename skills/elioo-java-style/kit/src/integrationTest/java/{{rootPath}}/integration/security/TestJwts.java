package {{root}}.integration.security;

import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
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

    private static final RSAKey KEY = newKey();
    private static final RSAKey OTHER_KEY = newKey();

    private TestJwts() {
    }

    /** A valid five-minute token for the subject, with the given roles in the "roles" claim. */
    public static String token(String subject, String... roles) {
        return sign(KEY, subject, Instant.now().plusSeconds(300), List.of(roles));
    }

    public static String expired(String subject) {
        return sign(KEY, subject, Instant.now().minusSeconds(120), List.of());
    }

    public static String signedByOtherKey(String subject) {
        return sign(OTHER_KEY, subject, Instant.now().plusSeconds(300), List.of());
    }

    public static RSAPublicKey publicKey() {
        try {
            return KEY.toRSAPublicKey();
        } catch (JOSEException e) {
            throw new IllegalStateException("test key", e);
        }
    }

    private static String sign(RSAKey key, String subject, Instant expiresAt, List<String> roles) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer(ISSUER)
                    .subject(subject)
                    .issueTime(Date.from(Instant.now().minusSeconds(600)))
                    .expirationTime(Date.from(expiresAt))
                    .jwtID(UUID.randomUUID().toString())
                    .claim("roles", roles)
                    .build();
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
