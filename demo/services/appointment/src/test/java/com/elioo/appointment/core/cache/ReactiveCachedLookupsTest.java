package com.elioo.appointment.core.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ConnectException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Every cache declares its size and expiry (GUIDE §9, accepted: P45): or the service refuses to start. */
@DisplayName("ReactiveCachedLookups")
class ReactiveCachedLookupsTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(Clock.class, () -> clock)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(ReactiveCachedLookups.class, DeviceHubCache.class);

    /** An adapter's cache: what an outbound adapter's constructor does. */
    @Configuration(proxyBeanMethods = false)
    static class DeviceHubCache {

        @Bean
        ReactiveCachedLookup<String, String> deviceHubCache(ReactiveCachedLookups cachedLookups) {
            return cachedLookups.create("device-hub");
        }
    }

    /** A cache whose name is not kebab-case. */
    @Configuration(proxyBeanMethods = false)
    static class BadlyNamedCache {

        @Bean
        ReactiveCachedLookup<String, String> badlyNamedCache(ReactiveCachedLookups cachedLookups) {
            return cachedLookups.create("Device Hub");
        }
    }

    private static String missing(String property) {
        return "Cache setting missing: elioo.cache.device-hub." + property
                + " (GUIDE §9: every cache declares its size and expiry)";
    }

    @Test
    @DisplayName("no max-size refuses the start, naming it")
    void missingMaxSizeRefusesStart() {
        runner.withPropertyValues("elioo.cache.device-hub.expire-after-write=5m")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(missing("max-size"));
                });
    }

    @Test
    @DisplayName("no expire-after-write refuses the start, naming it")
    void missingExpiryRefusesStart() {
        runner.withPropertyValues("elioo.cache.device-hub.max-size=1000")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(missing("expire-after-write"));
                });
    }

    @Test
    @DisplayName("a setting present but blank (an empty environment variable) is missing too")
    void blankSettingIsMissing() {
        runner.withPropertyValues("elioo.cache.device-hub.max-size=", "elioo.cache.device-hub.expire-after-write=5m")
                .run(context -> assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                        .hasMessage(missing("max-size")));
    }

    @ParameterizedTest(name = "{0}={1} refuses the start, naming it")
    @CsvSource(delimiter = '|', value = {
        "max-size           | 10k",
        "max-size           | 0",
        "max-size           | -1",
        "expire-after-write | 5 minutes",
        "expire-after-write | -5m",
        "expire-after-write | 0s",
        "serve-stale-for    | soon",
        "serve-stale-for    | -1h"
    })
    void malformedSettingRefusesStart(String property, String value) {
        runner.withPropertyValues("elioo.cache.device-hub.max-size=1000", "elioo.cache.device-hub.expire-after-write=5m",
                        "elioo.cache.device-hub." + property + "=" + value)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage("Cache setting invalid: elioo.cache.device-hub." + property
                                    + " (GUIDE §9: every cache declares its size and expiry)");
                });
    }

    @Test
    @DisplayName("serve-stale-for unset: a stale value is served for one hour after expiry, not longer")
    @SuppressWarnings("unchecked")
    void staleWindowDefaultsToOneHour() {
        runner.withPropertyValues("elioo.cache.device-hub.max-size=1000", "elioo.cache.device-hub.expire-after-write=5m")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ReactiveCachedLookup<String, String> lookup = context.getBean(ReactiveCachedLookup.class);
                    WebClientRequestException failure = new WebClientRequestException(
                            new ConnectException("Connection refused"), HttpMethod.GET,
                            URI.create("http://device-hub/readings"), HttpHeaders.EMPTY);
                    lookup.get("p1", key -> Mono.just("cached")).block();

                    clock.advance(Duration.ofHours(1).plusMinutes(4).plusSeconds(59));
                    StepVerifier.create(lookup.get("p1", key -> Mono.error(failure))).expectNext("cached").verifyComplete();

                    clock.advance(Duration.ofSeconds(2));
                    StepVerifier.create(lookup.get("p1", key -> Mono.error(failure)))
                            .expectErrorSatisfies(e -> assertThat(e).isSameAs(failure))
                            .verify();
                });
    }

    @Test
    @DisplayName("a name that is not kebab-case is refused")
    void badNameIsRefused() {
        new ApplicationContextRunner()
                .withBean(Clock.class, () -> clock)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withUserConfiguration(ReactiveCachedLookups.class, BadlyNamedCache.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("Cache name is not kebab-case ([a-z0-9-]+): Device Hub");
                });
    }

    @Test
    @DisplayName("one name, one cache: a second create of a name is refused")
    void sameNameTwiceIsRefused() {
        ReactiveCachedLookups cachedLookups = new ReactiveCachedLookups(new MockEnvironment()
                .withProperty("elioo.cache.device-hub.max-size", "1000")
                .withProperty("elioo.cache.device-hub.expire-after-write", "5m"), clock, new SimpleMeterRegistry());
        cachedLookups.create("device-hub");

        assertThatThrownBy(() -> cachedLookups.create("device-hub"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cache already created: device-hub (GUIDE §9: one cache per name)");
    }
}
