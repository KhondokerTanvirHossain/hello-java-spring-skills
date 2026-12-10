package com.elioo.appointment.core.flags;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.elioo.appointment.core.security.Caller;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FeatureProvider;
import dev.openfeature.sdk.ImmutableContext;
import dev.openfeature.sdk.Metadata;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.Reason;
import dev.openfeature.sdk.Value;

/**
 * The OpenFeature provider over the service's local ff4j (P41, spec §5.1): a boolean flag is an
 * ff4j feature, checked for the caller; a string flag is an ff4j property. Every answer is an
 * in-memory lookup in {@link FlagEngine}: no I/O and no lock of its own, safe on an event loop.
 * (The OpenFeature SDK around it takes a read lock per evaluation, which only its startup and
 * shutdown contend: no request ever waits on it.)
 *
 * <p>A flag the snapshot does not hold answers the caller's default with
 * {@link ErrorCode#FLAG_NOT_FOUND}, which is how the route gate tells "no flag" from "flag off".
 *
 * <p>The caller travels in the {@link EvaluationContext}: the targeting key is the user id and the
 * attribute {@value #ROLES} the role names and, for a caller with a tenant, {@value #TENANT_ID} its slug
 * ({@link #contextOf}). No targeting key is an anonymous
 * caller.
 *
 * <p>Each application context registers it on its own isolated OpenFeature API
 * ({@code OpenFeatureAPI.createIsolated()}), under a domain named after the service and never as the
 * global default, so two application contexts in one JVM (parallel Spring tests) never share a
 * provider.
 */
public final class Ff4jFlagProvider implements FeatureProvider {

    /** Evaluation-context attribute holding the caller's role names, as a list of strings. */
    public static final String ROLES = "roles";

    /** Evaluation-context attribute holding the caller's tenant slug (P51); absent for a caller with no tenant. */
    public static final String TENANT_ID = "tenantId";

    private static final Metadata METADATA = () -> "ff4j";
    private static final String ONLY_BOOLEAN_AND_STRING = "ff4j flags are booleans (features) or strings (properties)";

    private final FlagEngine engine;

    public Ff4jFlagProvider(FlagEngine engine) {
        this.engine = engine;
    }

    /** The evaluation context for {@code caller} ({@code null} = anonymous: no targeting key, no roles). */
    public static EvaluationContext contextOf(Caller caller) {
        if (caller == null) {
            return new ImmutableContext();
        }
        List<Value> roles = caller.roles().stream().sorted().map(Value::new).toList();
        Map<String, Value> attributes = new HashMap<>();
        attributes.put(ROLES, new Value(roles));
        if (caller.tenantId() != null) {
            attributes.put(TENANT_ID, new Value(caller.tenantId()));
        }
        return new ImmutableContext(caller.userId(), attributes);
    }

    @Override
    public Metadata getMetadata() {
        return METADATA;
    }

    @Override
    public ProviderEvaluation<Boolean> getBooleanEvaluation(String key, Boolean defaultValue, EvaluationContext ctx) {
        Optional<Boolean> on = engine.isOn(key, callerFrom(ctx));
        return on.isPresent()
                ? ProviderEvaluation.<Boolean>builder().value(on.get()).reason(Reason.TARGETING_MATCH.name()).build()
                : notFound(defaultValue);
    }

    @Override
    public ProviderEvaluation<String> getStringEvaluation(String key, String defaultValue, EvaluationContext ctx) {
        Optional<String> value = engine.property(key);
        return value.isPresent()
                ? ProviderEvaluation.<String>builder().value(value.get()).variant(value.get())
                        .reason(Reason.STATIC.name()).build()
                : notFound(defaultValue);
    }

    @Override
    public ProviderEvaluation<Integer> getIntegerEvaluation(String key, Integer defaultValue, EvaluationContext ctx) {
        return mismatch(defaultValue);
    }

    @Override
    public ProviderEvaluation<Double> getDoubleEvaluation(String key, Double defaultValue, EvaluationContext ctx) {
        return mismatch(defaultValue);
    }

    @Override
    public ProviderEvaluation<Value> getObjectEvaluation(String key, Value defaultValue, EvaluationContext ctx) {
        return mismatch(defaultValue);
    }

    private static <T> ProviderEvaluation<T> notFound(T defaultValue) {
        return ProviderEvaluation.<T>builder().value(defaultValue).reason(Reason.ERROR.name())
                .errorCode(ErrorCode.FLAG_NOT_FOUND).build();
    }

    private static <T> ProviderEvaluation<T> mismatch(T defaultValue) {
        return ProviderEvaluation.<T>builder().value(defaultValue).reason(Reason.ERROR.name())
                .errorCode(ErrorCode.TYPE_MISMATCH).errorMessage(ONLY_BOOLEAN_AND_STRING).build();
    }

    /** The caller in {@code ctx}; {@code null} (anonymous) when it has no targeting key. */
    private static Caller callerFrom(EvaluationContext ctx) {
        if (ctx == null || ctx.getTargetingKey() == null || ctx.getTargetingKey().isBlank()) {
            return null;
        }
        Set<String> roles = new LinkedHashSet<>();
        Value listed = ctx.getValue(ROLES);
        if (listed != null && listed.isList()) {
            for (Value role : listed.asList()) {
                if (role != null && role.isString()) {
                    roles.add(role.asString());
                }
            }
        }
        return new Caller(ctx.getTargetingKey(), roles, tenantFrom(ctx));
    }

    /** The tenant slug in {@code ctx}; {@code null} when absent or not a slug, so the global state applies. */
    private static String tenantFrom(EvaluationContext ctx) {
        Value tenant = ctx.getValue(TENANT_ID);
        return tenant != null && tenant.isString() && Caller.TENANT_SLUG.matcher(tenant.asString()).matches()
                ? tenant.asString() : null;
    }
}
