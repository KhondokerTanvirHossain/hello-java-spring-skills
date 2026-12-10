package com.elioo.appointment.core.idempotency;

import java.util.Map;
import java.util.regex.Pattern;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * One idempotent request's identity (P44): the caller's scope, the client's key, and the request
 * fingerprint. The fingerprint is set by {@link #withCommand(Object)} once the body is read.
 */
public final class IdempotencyKey {

    public static final String HEADER = "Idempotency-Key";

    private static final Pattern FORM = Pattern.compile("^[A-Za-z0-9_-]{1,255}$");

    private final String scope;
    private final String key;
    private final String method;
    private final String routePattern;
    private final Map<String, String> pathVariables;
    private final RequestFingerprint fingerprints;
    private final String fingerprint;

    private IdempotencyKey(String scope, String key, String method, String routePattern,
            Map<String, String> pathVariables, RequestFingerprint fingerprints, String fingerprint) {
        this.scope = scope;
        this.key = key;
        this.method = method;
        this.routePattern = routePattern;
        this.pathVariables = pathVariables;
        this.fingerprints = fingerprints;
        this.fingerprint = fingerprint;
    }

    /**
     * Checks the raw header value: missing is {@code FIELD_REQUIRED}; present but not 1-255 of
     * {@code [A-Za-z0-9_-]} (an empty value included) is {@code FIELD_INVALID}.
     */
    public static String checkHeader(String raw) {
        if (raw == null) {
            throw new AppException(ErrorCode.FIELD_REQUIRED, "Missing header: " + HEADER);
        }
        if (!FORM.matcher(raw).matches()) {
            throw new AppException(ErrorCode.FIELD_INVALID, "Invalid header: " + HEADER);
        }
        return raw;
    }

    /**
     * The scope of a caller's keys: its {@code userId}, and with a tenant (P51) {@code <tenantId>/<userId>}, so a key
     * never replays across tenants even where the keys' table names no tenant ({@code isolation=rls}) and the user id is
     * one a client chose ({@code ref:<id>}, T§5.3). A slug holds no {@code /}, so two scopes never read alike.
     */
    public static String scopeOf(Caller caller) {
        return caller.hasTenant() ? caller.tenantId() + "/" + caller.userId() : caller.userId();
    }

    public static IdempotencyKey of(String scope, String key, String method, String routePattern,
            Map<String, String> pathVariables, RequestFingerprint fingerprints) {
        return new IdempotencyKey(scope, key, method, routePattern, Map.copyOf(pathVariables), fingerprints, null);
    }

    /** A copy with the fingerprint computed from the request line and this command. */
    public IdempotencyKey withCommand(Object command) {
        return new IdempotencyKey(scope, key, method, routePattern, pathVariables, fingerprints,
                fingerprints.of(method, routePattern, pathVariables, command));
    }

    public String scope() {
        return scope;
    }

    public String key() {
        return key;
    }

    public String fingerprint() {
        if (fingerprint == null) {
            throw new IllegalStateException("The fingerprint is not set: call withCommand first");
        }
        return fingerprint;
    }
}
