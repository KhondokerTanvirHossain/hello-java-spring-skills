package com.elioo.gateway.auth.keycloak;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.elioo.gateway.auth.TokenCheck;
import com.elioo.gateway.auth.TokenVerdict;
import com.nimbusds.jwt.JWTParser;

import reactor.core.publisher.Mono;

/**
 * Asks the realm a token names. The realm comes from the token's own, unverified {@code iss}, and only to
 * choose where to ask: it must be exactly {@code shared.forRealm(realm).publicIssuer()} for a realm the
 * gateway knows (the configured one, or a tenant's that is not removed), else {@code Inactive("issuer")}
 * with no call at all. The realm's check then verifies the signature and asks its introspection, and the
 * answer's own {@code iss} must be the same issuer. No verdict is kept: every check is a fresh call.
 */
public final class RealmTokenCheck implements TokenCheck {

    private static final String REALMS = "/realms/";
    /** One path segment of letters, digits, dot, dash and underscore; no empty, slash or percent. */
    private static final Pattern REALM_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*");

    private final KeycloakEndpoints shared;
    private final KnownRealms realms;
    private final Function<String, TokenCheck> perRealm;
    /** Checks only, never verdicts; filled only for realms {@code realms} has said yes to. */
    private final Map<String, TokenCheck> checks = new ConcurrentHashMap<>();

    public RealmTokenCheck(KeycloakEndpoints shared, KnownRealms realms, Function<String, TokenCheck> perRealm) {
        this.shared = shared;
        this.realms = realms;
        this.perRealm = perRealm;
    }

    @Override
    public Mono<TokenVerdict> check(String token) {
        return Mono.defer(() -> {
            String issuer = unverifiedIssuer(token);
            if (issuer == null) {
                return Mono.just(new TokenVerdict.Inactive("malformed"));
            }
            String realm = knownRealmOf(issuer);
            if (realm == null) {
                return Mono.just(new TokenVerdict.Inactive("issuer"));
            }
            return checks.computeIfAbsent(realm, perRealm).check(token)
                    .map(verdict -> verdict instanceof TokenVerdict.Active active
                            && !issuer.equals(active.claims().issuer()) ? new TokenVerdict.Inactive("issuer") : verdict);
        });
    }

    /** The realm {@code issuer} names, when it is a known one and the issuer is exactly that realm's. */
    private String knownRealmOf(String issuer) {
        String base = shared.publicIssuer().toString();
        int at = base.indexOf(REALMS);
        if (at < 0 || !issuer.startsWith(base.substring(0, at + REALMS.length()))) {
            return null;
        }
        String realm = issuer.substring(at + REALMS.length());
        if (!REALM_NAME.matcher(realm).matches() || realm.contains("..") || !realms.contains(realm)) {
            return null;
        }
        return issuer.equals(shared.forRealm(realm).publicIssuer().toString()) ? realm : null;
    }

    private static String unverifiedIssuer(String token) {
        try {
            return JWTParser.parse(token).getJWTClaimsSet().getIssuer();
        } catch (java.text.ParseException | RuntimeException e) {
            return null;
        }
    }
}
