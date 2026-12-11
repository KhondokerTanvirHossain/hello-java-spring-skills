package com.elioo.flags.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.ff4j.core.Feature;
import org.ff4j.property.Property;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.InMemoryPropertyStore;
import org.ff4j.store.InMemoryFeatureStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import com.elioo.flags.tenant.TenantOverrides.SetResult;

@DisplayName("TenantOverrides: per-tenant route switches as ff4j properties")
class TenantOverridesTest {

    private static final String ROUTE = "route.GET./x";
    private static final String OTHER = "route.GET./y";

    private final InMemoryFeatureStore features = new InMemoryFeatureStore();
    private final InMemoryPropertyStore properties = new InMemoryPropertyStore();
    private final TenantOverrides overrides =
            new TenantOverrides(features, properties, TransactionOperations.withoutTransaction());

    private static List<String> fixedValues(Property<?> property) {
        return property.getFixedValues().stream().map(String::valueOf).sorted().toList();
    }

    @Test
    @DisplayName("an override is the property tenant.<slug>.<feature>, a string with fixed values false and true")
    void overrideIsATenantProperty() {
        features.create(new Feature(ROUTE, true));

        SetResult result = overrides.set("acme", Map.of(ROUTE, false));

        assertThat(result).isEqualTo(new SetResult(1, 0));
        Property<?> property = properties.readProperty("tenant.acme.route.GET./x");
        assertThat(property).isInstanceOf(PropertyString.class);
        assertThat(property.asString()).isEqualTo("false");
        assertThat(fixedValues(property)).containsExactly("false", "true");
        assertThat(overrides.get("acme")).containsExactly(Map.entry(ROUTE, false));
        assertThat(TenantOverrides.name("acme", ROUTE)).isEqualTo("tenant.acme.route.GET./x");
    }

    @Test
    @DisplayName("a feature that is not in the store is refused, and nothing is written, not even the valid ones")
    void unknownFeatureRefusedAndNothingWritten() {
        features.create(new Feature(ROUTE, true));
        Map<String, Boolean> request = new LinkedHashMap<>();
        request.put(ROUTE, false);
        request.put("route.GET./missing", true);

        assertThatThrownBy(() -> overrides.set("acme", request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("route.GET./missing");
        assertThat(properties.listPropertyNames()).isEmpty();
    }

    @Test
    @DisplayName("an override whose property name is over 100 characters is refused before anything is written")
    void overrideNameOver100CharactersIs400() {
        String longFeature = "route.GET./" + "x".repeat(85);
        features.create(new Feature(longFeature, true));
        features.create(new Feature(ROUTE, true));
        Map<String, Boolean> request = new LinkedHashMap<>();
        request.put(ROUTE, false);
        request.put(longFeature, false);

        assertThatThrownBy(() -> TenantOverrides.name("acme", longFeature))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("overrides." + longFeature + ": name longer than 100 characters");
        assertThatThrownBy(() -> overrides.set("acme", request)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name longer than 100 characters");
        assertThat(properties.listPropertyNames()).isEmpty();
    }

    @Test
    @DisplayName("removeAll deletes every override of that tenant and no other's, acme-2 and beta included")
    void removeAllDeletesOnlyThatTenant() {
        features.create(new Feature(ROUTE, true));
        features.create(new Feature(OTHER, true));
        overrides.set("acme", Map.of(ROUTE, false, OTHER, false));
        overrides.set("acme-2", Map.of(ROUTE, false));
        overrides.set("beta", Map.of(ROUTE, true));

        assertThat(overrides.removeAll("acme")).isEqualTo(2);

        assertThat(overrides.get("acme")).isEmpty();
        assertThat(overrides.get("acme-2")).containsEntry(ROUTE, false);
        assertThat(overrides.get("beta")).containsEntry(ROUTE, true);
        assertThat(overrides.removeAll("acme")).isZero();
    }

    @Test
    @DisplayName("setting the same value again counts unchanged; a new value counts set")
    void setTwiceCountsUnchanged() {
        features.create(new Feature(ROUTE, true));
        features.create(new Feature(OTHER, true));

        assertThat(overrides.set("acme", Map.of(ROUTE, false))).isEqualTo(new SetResult(1, 0));
        assertThat(overrides.set("acme", Map.of(ROUTE, false))).isEqualTo(new SetResult(0, 1));
        assertThat(overrides.set("acme", Map.of(ROUTE, true, OTHER, false))).isEqualTo(new SetResult(2, 0));
        assertThat(overrides.get("acme")).containsEntry(ROUTE, true).containsEntry(OTHER, false);
    }

    @Test
    @DisplayName("clear removes one override and is a no-op when there is none")
    void clearRemovesOne() {
        features.create(new Feature(ROUTE, true));
        overrides.set("acme", Map.of(ROUTE, false));

        overrides.clear("acme", ROUTE);
        overrides.clear("acme", ROUTE);

        assertThat(overrides.get("acme")).isEmpty();
    }

    @Test
    @DisplayName("a slug outside [a-z][a-z0-9-]{1,30} is refused by every method")
    void badSlugRefused() {
        for (String slug : new String[] {"", "A", "a", "1abc", "ab_c", "a.b", "a".repeat(32), null}) {
            assertThatThrownBy(() -> overrides.get(slug)).as("get %s", slug).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> overrides.removeAll(slug)).as("removeAll %s", slug)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(overrides.get("a".repeat(31))).isEmpty();
    }
}
