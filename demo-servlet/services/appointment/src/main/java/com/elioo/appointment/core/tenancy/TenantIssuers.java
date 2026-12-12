package com.elioo.appointment.core.tenancy;

import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

import com.elioo.appointment.core.migrate.RunMode;

/**
 * Which token issuers a service believes (P51, R3): the shared realm's, and the realm of every tenant in the
 * {@link TenantDirectory} that uses realm mode. The realm is the record's {@code identity.realm}, never derived from the
 * tenant id; the issuer is {@code elioo.tenancy.issuer-base} plus that realm. The directory is read on every question, so
 * a realm that arrives (or is removed) counts from the next request. Until the directory has been read to the end of
 * {@code platform.tenant.v1} once ({@link TenantDirectory#caughtUp()}) no realm is trusted and every realm under the
 * base is pending: a realm held as a live tenant's may be one whose {@code removed} record is still to come.
 */
public final class TenantIssuers {

    private static final Pattern REALM = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*$");
    /** Where a Keycloak realm serves its key set, after the realm's own path. */
    private static final String REALM_KEYS = "/protocol/openid-connect/certs";

    private final TenantDirectory directory;
    private final String base;
    private final String shared;

    /**
     * @param sharedIssuer {@code spring.security.oauth2.resourceserver.jwt.issuer-uri}; none when blank
     */
    public TenantIssuers(TenantDirectory directory, TenancyProperties properties, String sharedIssuer) {
        this.directory = directory;
        this.base = normalisedBase(properties.issuerBase());
        this.shared = sharedIssuer == null || sharedIssuer.isBlank() ? null : sharedIssuer;
    }

    /**
     * True for the shared realm's issuer ({@code spring.security.oauth2.resourceserver.jwt.issuer-uri}) and, once the
     * directory has caught up, for {@code issuerBase + realm} of every directory tenant with mode REALM and status other
     * than REMOVED.
     */
    public boolean trusted(String issuer) {
        if (issuer == null) {
            return false;
        }
        if (issuer.equals(shared)) {
            return true;
        }
        return directory.caughtUp() && realmOf(issuer).filter(realm -> directory.all().stream()
                .anyMatch(tenant -> tenant.status() != TenantStatus.REMOVED
                        && tenant.modes().contains(TenantMode.REALM)
                        && realm.equals(tenant.identity().realm()))).isPresent();
    }

    /**
     * An issuer under the issuer base whose realm no directory record names yet (R3): the service cannot tell a realm
     * that is new from one that does not exist, and the gateway has already refused the second, so it is answered
     * {@code TENANT_NOT_READY}. Until the directory has caught up every realm under the base is pending. Once it has, a
     * realm a record names, whatever its status or modes, is never pending.
     */
    public boolean pending(String issuer) {
        if (issuer == null || issuer.equals(shared)) {
            return false;
        }
        return realmOf(issuer).filter(realm -> !directory.caughtUp() || directory.all().stream()
                .noneMatch(tenant -> realm.equals(tenant.identity().realm()))).isPresent();
    }

    private Optional<String> realmOf(String issuer) {
        return realmUnder(base, issuer);
    }

    /**
     * Where the decoder of a trusted issuer fetches its keys; empty when it finds them from the issuer itself
     * ({@code withIssuerLocation}). The shared issuer's keys come from Boot's {@code jwk-set-uri} when that is set; a realm's,
     * when {@code elioo.tenancy.internal-issuer-base} is set, from that base plus the realm plus
     * {@code /protocol/openid-connect/certs}, so they are fetched inside the cluster. Either way the token's {@code iss} is
     * checked against the issuer itself.
     *
     * @param sharedIssuer      {@code spring.security.oauth2.resourceserver.jwt.issuer-uri}; none when blank
     * @param sharedKeySetUri   {@code spring.security.oauth2.resourceserver.jwt.jwk-set-uri}; none when blank
     */
    static Optional<String> keySetUri(TenancyProperties properties, String sharedIssuer, String sharedKeySetUri,
            String issuer) {
        if (sharedKeySetUri != null && !sharedKeySetUri.isBlank() && issuer.equals(sharedIssuer)) {
            return Optional.of(sharedKeySetUri);
        }
        String internalBase = normalisedBase(properties.internalIssuerBase());
        if (internalBase == null) {
            return Optional.empty();
        }
        return realmUnder(normalisedBase(properties.issuerBase()), issuer).map(realm -> internalBase + realm + REALM_KEYS);
    }

    /** {@code elioo.tenancy.issuer-base} (or {@code internal-issuer-base}) ending in {@code /}; null when unset. */
    static String normalisedBase(String issuerBase) {
        return issuerBase == null || issuerBase.isBlank() ? null : issuerBase.endsWith("/") ? issuerBase : issuerBase + "/";
    }

    /**
     * The realm of an issuer that is exactly the (normalised) issuer base and one realm segment; empty for any other issuer,
     * and when there is no base.
     */
    static Optional<String> realmUnder(String base, String issuer) {
        if (base == null || issuer == null || !issuer.startsWith(base)) {
            return Optional.empty();
        }
        String realm = issuer.substring(base.length());
        return REALM.matcher(realm).matches() ? Optional.of(realm) : Optional.empty();
    }

    /**
     * The condition of every bean that serves realm issuers: {@code elioo.tenancy.issuer-base} is set, not blank. The
     * value is only tested, never put into an expression, so no value of it can fail the context with a parse error.
     */
    static final class IssuerBaseSet extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return RunMode.isSet(context.getEnvironment(), "elioo.tenancy.issuer-base")
                    ? ConditionOutcome.match("realm issuers under elioo.tenancy.issuer-base")
                    : ConditionOutcome.noMatch("no elioo.tenancy.issuer-base: the shared issuer only");
        }
    }
}
