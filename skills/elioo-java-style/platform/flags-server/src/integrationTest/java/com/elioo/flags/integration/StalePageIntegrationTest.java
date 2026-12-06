package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.ff4j.core.Feature;
import org.ff4j.property.PropertyString;
import org.ff4j.springjdbc.store.FeatureStoreSpringJdbc;
import org.ff4j.springjdbc.store.PropertyStoreSpringJdbc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.store.RegisteredFlags;
import com.elioo.flags.store.RegisteredFlags.Kind;

@DisplayName("Stale flags page")
class StalePageIntegrationTest extends AbstractFlagsServerTest {

    private static final String PAGE = "/flags/stale";

    private final String tag = "t8-" + UUID.randomUUID();

    @Autowired
    private FeatureStoreSpringJdbc rawFeatures;
    @Autowired
    private PropertyStoreSpringJdbc rawProperties;
    @Autowired
    private RegisteredFlags registered;

    @AfterEach
    void cleanUp() {
        ownerJdbc().sql("DELETE FROM flags.flag_registration WHERE uid LIKE :p").param("p", tag + "%").update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_features WHERE feat_uid LIKE :p").param("p", tag + "%").update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_properties WHERE property_id LIKE :p").param("p", tag + "%").update();
        ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target LIKE :p").param("p", tag + "%").update();
    }

    private String route(String name, boolean enabled, int daysAgo, boolean released) {
        String uid = tag + "-" + name;
        rawFeatures.create(new Feature(uid, enabled, "d", "g", Set.of()));
        registered.touch(uid, Kind.ROUTE, "svc-" + tag, released, Instant.now().minus(Duration.ofDays(daysAgo)));
        return uid;
    }

    private String body() {
        HttpResponse<String> answer = signInAsAdmin().get(PAGE);
        assertThat(answer.statusCode()).isEqualTo(200);
        return answer.body();
    }

    @Test
    @DisplayName("a flag not registered for 31 days is listed; one registered 29 days ago is not")
    void notRegisteredFor30DaysIsListed() {
        String old = route("old", true, 31, true);
        String recent = route("recent", true, 29, true);

        assertThat(body()).contains(old).doesNotContain(recent);
    }

    @Test
    @DisplayName("a feature and a property no service registered are listed")
    void neverRegisteredIsListed() {
        String feature = tag + "-feature";
        String property = tag + "-property";
        rawFeatures.create(new Feature(feature, true, "d", "g", Set.of()));
        rawProperties.createProperty(new PropertyString(property, "v"));

        assertThat(body()).contains(feature).contains(property).contains("never");
    }

    @Test
    @DisplayName("a released route that is switched off is listed; a released one that is on is not")
    void releasedRouteSwitchedOffIsListed() {
        String off = route("off", false, 1, true);
        String on = route("on", true, 1, true);
        String notReleased = route("unreleased", false, 1, false);

        String page = body();
        assertThat(page).contains(off).doesNotContain(on).doesNotContain(notReleased);
    }

    @Test
    @DisplayName("a flag registered today, released and on, is not listed")
    void healthyRegisteredFlagIsNotListed() {
        String healthy = route("healthy", true, 0, true);

        assertThat(body()).doesNotContain(healthy);
    }

    @Test
    @DisplayName("each entry links to the console tab of its kind")
    void eachEntryLinksToTheConsole() {
        String feature = route("linked", true, 40, true);
        String property = tag + "-prop";
        rawProperties.createProperty(new PropertyString(property, "v"));

        String page = body();
        assertThat(page).containsPattern("href=\"/ff4j-console/features\"[^>]*>" + feature + "<");
        assertThat(page).containsPattern("href=\"/ff4j-console/properties\"[^>]*>" + property + "<");
    }

    @Test
    @DisplayName("only GET exists: a POST with CSRF answers 405")
    void onlyGetExists() {
        ConsoleSession session = signInAsAdmin();
        session.get(PAGE);

        assertThat(session.postForm(PAGE, Map.of()).statusCode()).isEqualTo(405);
    }

    @Test
    @DisplayName("an anonymous visitor is sent to the sign-in page")
    void anonymousIsRedirectedToLogin() {
        ConsoleSession anonymous = ConsoleSession.anonymous(baseUrl());

        HttpResponse<String> answer = anonymous.get(PAGE);

        assertThat(answer.statusCode()).isEqualTo(302);
        assertThat(anonymous.location(answer)).startsWith("/login");
    }
}
