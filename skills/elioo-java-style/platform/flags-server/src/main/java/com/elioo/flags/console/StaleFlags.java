package com.elioo.flags.console;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.property.store.PropertyStore;
import org.springframework.stereotype.Component;

import com.elioo.flags.config.FlagsServerProperties;
import com.elioo.flags.console.StaleReport.Entry;
import com.elioo.flags.store.RegisteredFlags;
import com.elioo.flags.store.RegisteredFlags.Kind;
import com.elioo.flags.store.RegisteredFlags.RegisteredFlag;

/**
 * Works out the stale page (§5.5) from the stores and the registration rows. Nothing is cached: every
 * call reads the current state.
 */
@Component
public class StaleFlags {

    static final String FEATURE = "FEATURE";
    static final String PROPERTY = "PROPERTY";
    private static final String TENANT_PREFIX = "tenant.";
    private static final String FEATURES_LINK = ConsoleServletConfig.CONSOLE_PATH + "/features";
    private static final String PROPERTIES_LINK = ConsoleServletConfig.CONSOLE_PATH + "/properties";

    private final FeatureStore features;
    private final PropertyStore properties;
    private final RegisteredFlags registered;
    private final FlagsServerProperties settings;
    private final Clock clock;

    public StaleFlags(FeatureStore features, PropertyStore properties, RegisteredFlags registered,
            FlagsServerProperties settings, Clock clock) {
        this.features = features;
        this.properties = properties;
        this.registered = registered;
        this.settings = settings;
        this.clock = clock;
    }

    public StaleReport report() {
        Map<String, Feature> featureByUid = features.readAll();
        // A tenant's override is written by the tenant registry, never registered by a service: not stale.
        Set<String> propertyNames = new TreeSet<>(properties.listPropertyNames().stream()
                .filter(name -> !name.startsWith(TENANT_PREFIX)).toList());
        Map<String, RegisteredFlag> registrations = new HashMap<>();
        registered.all().forEach(flag -> registrations.put(flag.uid(), flag));
        Instant cutoff = Instant.now(clock).minus(settings.staleAfter());

        List<Entry> notRegisteredRecently = new ArrayList<>();
        List<Entry> releasedRouteOff = new ArrayList<>();
        for (RegisteredFlag flag : registrations.values()) {
            boolean feature = featureByUid.containsKey(flag.uid());
            if (!feature && !propertyNames.contains(flag.uid())) {
                continue;
            }
            if (flag.lastRegisteredAt().isBefore(cutoff)) {
                notRegisteredRecently.add(entry(flag.uid(), feature, flag));
            }
            if (feature && flag.kind() == Kind.ROUTE && Boolean.TRUE.equals(flag.released())
                    && !featureByUid.get(flag.uid()).isEnable()) {
                releasedRouteOff.add(entry(flag.uid(), true, flag));
            }
        }
        List<Entry> neverRegistered = new ArrayList<>();
        featureByUid.keySet().stream().filter(uid -> !registrations.containsKey(uid))
                .forEach(uid -> neverRegistered.add(entry(uid, true, null)));
        propertyNames.stream().filter(name -> !registrations.containsKey(name))
                .forEach(name -> neverRegistered.add(entry(name, false, null)));

        Comparator<Entry> byUid = Comparator.comparing(Entry::uid);
        notRegisteredRecently.sort(byUid);
        releasedRouteOff.sort(byUid);
        neverRegistered.sort(byUid);
        return new StaleReport(notRegisteredRecently, neverRegistered, releasedRouteOff);
    }

    private static Entry entry(String uid, boolean feature, RegisteredFlag flag) {
        return new Entry(uid, feature ? FEATURE : PROPERTY, flag == null ? null : flag.service(),
                flag == null ? null : flag.lastRegisteredAt(), feature ? FEATURES_LINK : PROPERTIES_LINK);
    }
}
