package com.elioo.flags.api;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.property.Property;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.PropertyStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import com.elioo.flags.api.RegistrationRequest.Route;
import com.elioo.flags.api.RegistrationRequest.Switch;
import com.elioo.flags.audit.Actor;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;
import com.elioo.flags.store.RegisteredFlags;
import com.elioo.flags.store.RegisteredFlags.Kind;

import lombok.extern.slf4j.Slf4j;

/**
 * Applies a valid registration (§5.3): create-only, in one transaction, as the service.
 *
 * <p>A missing route flag is created in the service's group, on when released and off when not; a
 * missing switch is created as a string property with its default as the value and its variants as
 * the fixed values. Whatever exists is never changed, except for two things: an existing switch
 * gains the variants it lacks (its value kept), and the release rule switches on a route the
 * service now registers released, when a registration created it off and no person has acted on it
 * since. Every registered uid has its {@code last_registered_at} moved to now.
 *
 * <p>The stores are the audited ones, so each creation, release or new variant writes its row in this
 * transaction, with the actor {@code registration:<service>} bound around it. The transaction first
 * takes the service's advisory lock: two instances of one service registering at once (a rolling
 * deploy) run one after the other, and the second finds the first one's flags.
 */
@Component
@Slf4j
public class Registrar {

    private static final String SERVICE_LOCK = "SELECT pg_advisory_xact_lock(hashtext(:service))";

    private final FeatureStore features;
    private final PropertyStore properties;
    private final RegisteredFlags registered;
    private final AuditTrail audit;
    private final TransactionOperations tx;
    private final JdbcClient jdbc;
    private final Clock clock;

    public Registrar(FeatureStore features, PropertyStore properties, RegisteredFlags registered,
                     AuditTrail audit, TransactionOperations tx, JdbcClient jdbc, Clock clock) {
        this.features = features;
        this.properties = properties;
        this.registered = registered;
        this.audit = audit;
        this.tx = tx;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Registers a request that has no {@link RegistrationRequest#violations() violation}. */
    public RegistrationResult register(RegistrationRequest request) {
        String service = request.service();
        RegistrationResult result = ScopedValue.where(Actor.BOUND, Actor.registration(service))
                .call(() -> tx.execute(status -> apply(request)));
        log.info("Registration of {}: {} created, {} released, {} unchanged", service, result.created(),
                result.released(), result.unchanged());
        return result;
    }

    private RegistrationResult apply(RegistrationRequest request) {
        String service = request.service();
        jdbc.sql(SERVICE_LOCK).param("service", service).query().listOfRows();
        Instant now = Instant.now(clock);
        int created = 0;
        int released = 0;
        int unchanged = 0;
        for (Route route : request.routes()) {
            String flag = route.flag();
            boolean isReleased = route.released();
            if (!features.exist(flag)) {
                features.create(new Feature(flag, isReleased, null, service));
                created++;
            } else if (isReleased && releasable(flag)) {
                features.enable(flag);
                released++;
            } else {
                unchanged++;
            }
            registered.touch(flag, Kind.ROUTE, service, isReleased, now);
        }
        List<Switch> switches = request.switches();
        for (int i = 0; i < switches.size(); i++) {
            Switch item = switches.get(i);
            if (!properties.existProperty(item.name())) {
                properties.createProperty(new PropertyString(item.name(), item.defaultVariant(), Set.copyOf(item.variants())));
                created++;
            } else {
                addMissingVariants(item, "switches[" + i + "]");
                unchanged++;
            }
            registered.touch(item.name(), Kind.SWITCH, service, null, now);
        }
        return new RegistrationResult(created, released, unchanged);
    }

    /** The release rule (§5.3 3): off, created off by a registration, and untouched by a person since. */
    private boolean releasable(String flag) {
        return !features.read(flag).isEnable()
                && audit.createdOffByRegistration(flag)
                && !audit.changedByUserSinceCreated(flag);
    }

    /**
     * Adds the variants the switch lacks to its fixed values; its value and everything else stay. A
     * switch with no fixed values takes any value, so it lacks none; a property that is not a string
     * is not a switch this service can widen, and is left as it is.
     */
    private void addMissingVariants(Switch item, String field) {
        Property<?> existing = properties.readProperty(item.name());
        if (!(existing instanceof PropertyString current) || current.getFixedValues() == null
                || current.getFixedValues().isEmpty()) {
            return;
        }
        Set<String> fixed = new LinkedHashSet<>(current.getFixedValues());
        if (!fixed.addAll(item.variants())) {
            return;
        }
        if (RegistrationRequest.storedLength(fixed) > RegistrationRequest.MAX_FIXED_VALUES) {
            throw new AppException(ErrorCode.FIELD_INVALID, field + ".variants: longer than "
                    + RegistrationRequest.MAX_FIXED_VALUES + " characters as stored with the switch's own");
        }
        current.setFixedValues(fixed);
        properties.updateProperty(current);
    }
}
