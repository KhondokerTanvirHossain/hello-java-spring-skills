package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.core.FlippingExecutionContext;
import org.ff4j.store.InMemoryFeatureStore;
import org.ff4j.strategy.AbstractFlipStrategy;
import org.ff4j.strategy.PonderationStrategy;
import org.ff4j.strategy.ServerFilterStrategy;
import org.ff4j.strategy.WhiteListStrategy;
import org.ff4j.strategy.el.ExpressionFlipStrategy;
import org.ff4j.strategy.time.OfficeHourStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import com.elioo.appointment.core.security.Caller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The local ff4j instance (P41, spec §5.2): ff4j's own rules, evaluated in memory with the
 * caller's id and roles, swapped whole on every refresh.
 */
@DisplayName("FlagEngine")
class FlagEngineTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T08:00:00Z"), ZoneOffset.UTC);
    private static final Caller U1 = new Caller("u1", Set.of());
    private static final Caller U2 = new Caller("u2", Set.of());
    private static final Caller A_DOCTOR = new Caller("d1", Set.of("DOCTOR"));
    private static final Caller A_PATIENT = new Caller("p1", Set.of("PATIENT"));
    private static final Caller ANONYMOUS = null;

    private final FlagEngine engine = new FlagEngine(CLOCK);
    private final Logger engineLog = (Logger) LoggerFactory.getLogger(FlagEngine.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        logged.start();
        engineLog.addAppender(logged);
    }

    @AfterEach
    void release() {
        engineLog.detachAppender(logged);
    }

    private static FlagDocument doc(Feature... features) {
        Map<String, Feature> byUid = new LinkedHashMap<>();
        for (Feature feature : features) {
            byUid.put(feature.getUid(), feature);
        }
        return new FlagDocument(byUid, Map.of());
    }

    private static String fixture(String name) {
        try (InputStream in = FlagEngineTest.class.getResourceAsStream("/flags/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static FlagDocument fixtureDocument() {
        return FlagDocument.parse(fixture("features.json"), fixture("properties.json"));
    }

    /** ff4j's test-expressionFlipStategy-ok.xml: A on, B and C as given, D = A & B | !C | B. */
    private static FlagDocument expressionDoc(boolean b, boolean c) {
        return doc(new Feature("A", true), new Feature("B", b), new Feature("C", c),
                new Feature("D", true, null, null, null, new ExpressionFlipStrategy("D", "A & B | !C | B")));
    }

    private static FlagDocument twoExpressions() {
        return doc(new Feature("a", true), new Feature("b", false), new Feature("c", true),
                new Feature("x", true, null, null, null, new ExpressionFlipStrategy("x", "a & c")),
                new Feature("y", true, null, null, null, new ExpressionFlipStrategy("y", "a & b")));
    }

    private List<ILoggingEvent> warnings() {
        return logged.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    }

    @Nested
    @DisplayName("lookup")
    class Lookup {

        @Test
        @DisplayName("a feature or property that does not exist is empty, so the caller's default applies")
        void missingFeatureIsEmpty() {
            engine.replace(doc(new Feature("other", true)));

            assertThat(engine.isOn("x", U1)).isEmpty();
            assertThat(engine.property("p")).isEmpty();
        }

        @Test
        @DisplayName("a feature with no strategy and no permission is its enable value")
        void enableDecides() {
            engine.replace(doc(new Feature("on", true), new Feature("off", false)));

            assertThat(engine.isOn("on", U1)).contains(true);
            assertThat(engine.isOn("off", U1)).contains(false);
            assertThat(engine.isOn("on", ANONYMOUS)).contains(true);
        }
    }

    @Nested
    @DisplayName("strategies")
    class Strategies {

        @Test
        @DisplayName("a whitelist matches the caller's id; an anonymous caller is not on it")
        void whitelistStrategyUsesCallerId() {
            engine.replace(doc(new Feature("beta", true, null, null, null, new WhiteListStrategy("u1"))));

            assertThat(engine.isOn("beta", U1)).contains(true);
            assertThat(engine.isOn("beta", U2)).contains(false);
            assertThat(engine.isOn("beta", ANONYMOUS)).contains(false);
        }

        @Test
        @DisplayName("a percentage rollout is ff4j's: per call, so weight 0 is always off and weight 1 always on")
        void ponderationFollowsFf4jSemantics() {
            engine.replace(doc(new Feature("never", true, null, null, null, new PonderationStrategy(0.0)),
                    new Feature("always", true, null, null, null, new PonderationStrategy(1.0))));

            for (int i = 0; i < 100; i++) {
                assertThat(engine.isOn("never", U1)).contains(false);
                assertThat(engine.isOn("always", U1)).contains(true);
            }
        }

        @Test
        @DisplayName("an expression keeps ff4j's semantics (ff4j's own ExpressionFlipStategyTest cases)")
        void expressionFollowsFf4jSemantics() {
            // A & B | !C | B, with A on, B and C off (ff4j's test-expressionFlipStategy-ok.xml)
            engine.replace(expressionDoc(false, false));
            assertThat(engine.isOn("D", U1)).contains(true);

            engine.replace(expressionDoc(false, true));
            assertThat(engine.isOn("D", U1)).contains(false);

            engine.replace(expressionDoc(true, false));
            assertThat(engine.isOn("D", U1)).contains(true);
        }

        @Test
        @DisplayName("an expression ignores ff4j's static expression map, so another feature cannot change it")
        void expressionHasNoSharedState() {
            engine.replace(expressionDoc(false, false));

            new ExpressionFlipStrategy("D", "C");   // ff4j's class rewrites its static map for "D"

            assertThat(engine.isOn("D", U1)).contains(true);
        }

        @Test
        @DisplayName("an expression in the execution context overrides the feature's, as in ff4j")
        void expressionContextOverrides() {
            FeatureStore store = new InMemoryFeatureStore(new LinkedHashMap<>(expressionDoc(false, false).features()));
            LocalExpressionStrategy strategy = new LocalExpressionStrategy("A & B | !C | B");
            FlippingExecutionContext context = new FlippingExecutionContext();

            context.putString(ExpressionFlipStrategy.PARAM_EXPRESSION, "D");
            assertThat(strategy.evaluate("D", store, context)).isTrue();
            context.putString(ExpressionFlipStrategy.PARAM_EXPRESSION, "TOTO");
            assertThat(strategy.evaluate("D", store, context)).isFalse();
        }

        @Test
        @DisplayName("two expressions evaluated by many threads during replaces always answer right")
        void expressionIsThreadSafe() throws Exception {
            // Given: x = a & c is on, y = a & b is off, in two equal documents swapped in turn
            FlagDocument first = twoExpressions();
            FlagDocument second = twoExpressions();
            engine.replace(first);
            int threads = 8;
            int calls = 2_000;
            AtomicInteger wrong = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<?>> running = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    running.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < calls; i++) {
                            if (!engine.isOn("x", U1).equals(Optional.of(true))
                                    || !engine.isOn("y", U1).equals(Optional.of(false))) {
                                wrong.incrementAndGet();
                            }
                        }
                        return null;
                    }));
                }
                running.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        engine.replace(i % 2 == 0 ? second : first);
                    }
                    return null;
                }));

                // When
                start.countDown();
                for (Future<?> task : running) {
                    task.get(30, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            // Then
            assertThat(wrong).hasValue(0);
        }

        @Test
        @DisplayName("a server filter resolves the host name once per replace, never during a check")
        void serverFilterResolvesHostOnceAtReplace() {
            AtomicInteger lookups = new AtomicInteger();
            FlagEngine onDev01 = new FlagEngine(CLOCK, () -> {
                lookups.incrementAndGet();
                return "dev01";
            });
            // ff4j's test-serverFilterStrategy.xml: grantedServers "dev01, dev02, dev03", read by init
            ServerFilterStrategy servers = new ServerFilterStrategy();
            servers.init("first", Map.of("grantedServers", "dev01, dev02, dev03"));
            ServerFilterStrategy others = new ServerFilterStrategy();
            others.init("second", Map.of("grantedServers", "dev02"));

            onDev01.replace(doc(new Feature("first", true, null, null, null, servers),
                    new Feature("second", true, null, null, null, others)));
            for (int i = 0; i < 100; i++) {
                assertThat(onDev01.isOn("first", U1)).contains(true);
                assertThat(onDev01.isOn("second", U1)).contains(false);
            }
            assertThat(lookups).hasValue(1);

            onDev01.replace(doc(new Feature("plain", true)));
            assertThat(lookups).hasValue(1);
        }

        @Test
        @DisplayName("a server filter matches a serverHostName in the context, as in ff4j's ServerFilterStrategyTest")
        void serverFilterContextHostName() {
            LocalServerFilterStrategy strategy = new LocalServerFilterStrategy("dev01, dev02, dev03", "elsewhere");
            FlippingExecutionContext context = new FlippingExecutionContext();

            context.addValue(ServerFilterStrategy.SERVER_HOSTNAME, "dev01");
            assertThat(strategy.evaluate("first", null, context)).isTrue();
            context.addValue(ServerFilterStrategy.SERVER_HOSTNAME, "newFeature");
            assertThat(strategy.evaluate("first", null, context)).isFalse();
        }

        @Test
        @DisplayName("a host name that cannot be resolved makes server filters off, with one WARN")
        void serverFilterHostNameFailure() {
            FlagEngine noHost = new FlagEngine(CLOCK, () -> {
                throw new IllegalArgumentException("Cannot find the target host by itself");
            });
            ServerFilterStrategy servers = new ServerFilterStrategy();
            servers.init("first", Map.of("grantedServers", "dev01"));
            FlagDocument document = doc(new Feature("first", true, null, null, null, servers));

            noHost.replace(document);
            noHost.replace(document);

            assertThat(noHost.isOn("first", U1)).contains(false);
            assertThat(warnings()).singleElement().satisfies(event ->
                    assertThat(event.getFormattedMessage()).contains("Local host name not resolved"));
        }

        @Test
        @DisplayName("an expression over other features reads only the local snapshot, with no network")
        void expressionReadsOnlyTheLocalSnapshot() {
            FlagDocument fromServer = fixtureDocument();
            Map<String, Feature> bOff = new LinkedHashMap<>(fromServer.features());
            bOff.put("meds.b", new Feature("meds.b", false, null, "meds"));
            RefusingProxySelector network = new RefusingProxySelector();

            ProxySelector original = ProxySelector.getDefault();
            ProxySelector.setDefault(network);
            try {
                // Given: meds.a and meds.b both on, as fetched
                engine.replace(fromServer);
                // When & Then
                assertThat(engine.isOn("meds.a-and-b", U1)).contains(true);

                engine.replace(new FlagDocument(bOff, fromServer.properties()));
                assertThat(engine.isOn("meds.a-and-b", U1)).contains(false);
            } finally {
                ProxySelector.setDefault(original);
            }

            assertThat(network.attempts).hasValue(0);
        }

        @Test
        @DisplayName("a strategy class the service lacks falls back to enable, with one WARN naming the class")
        void missingCustomStrategyFallsBackToEnable() {
            engine.replace(fixtureDocument());
            engine.replace(fixtureDocument());

            assertThat(engine.isOn("meds.custom", U1)).contains(true);
            assertThat(warnings()).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                    .contains("com.example.Nope").contains("meds.custom").doesNotContain("search"));
        }
    }

    @Nested
    @DisplayName("parse() fails loudly")
    class ParseContract {

        @Test
        @DisplayName("an HTML error page instead of JSON throws")
        void htmlPageThrows() {
            assertThatThrownBy(() -> FlagDocument.parse("<html><body>502 Bad Gateway</body></html>", "[]"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("Bad Gateway");
        }

        @Test
        @DisplayName("an object instead of an array ({} or an error envelope) throws")
        void objectThrows() {
            assertThatThrownBy(() -> FlagDocument.parse("{}", "[]")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> FlagDocument.parse("[]", "{\"error\":{\"code\":\"UNAUTHORIZED\"}}"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("a feature without a uid, or a property without a name, throws")
        void entryWithoutIdThrows() {
            assertThatThrownBy(() -> FlagDocument.parse("[{}]", "[]")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> FlagDocument.parse("[]", "[{}]")).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("empty arrays are a valid, empty document")
        void emptyArraysAreEmpty() {
            FlagDocument document = FlagDocument.parse("[]", "[]");

            assertThat(document.features()).isEmpty();
            assertThat(document.properties()).isEmpty();
        }
    }

    @Nested
    @DisplayName("strategies that cannot be configured")
    class FailClosed {

        private static final String BROKEN = """
                [ {"uid":"no-list","enable":true,
                   "flippingStrategy":{"type":"org.ff4j.strategy.WhiteListStrategy","initParams":{}}},
                  {"uid":"not-a-strategy","enable":true,
                   "flippingStrategy":{"type":"java.lang.String","initParams":{}}},
                  {"uid":"no-expression","enable":true,
                   "flippingStrategy":{"type":"org.ff4j.strategy.el.ExpressionFlipStrategy","initParams":{}}},
                  {"uid":"no-servers","enable":true,
                   "flippingStrategy":{"type":"org.ff4j.strategy.ServerFilterStrategy","initParams":{}}},
                  {"uid":"bad-holiday","enable":true,
                   "flippingStrategy":{"type":"org.ff4j.strategy.time.OfficeHourStrategy",
                                       "initParams":{"publicHolidays":"20152-01-xx01,2015-05-01"}}} ]
                """;

        @Test
        @DisplayName("make the feature off, with one WARN per feature naming it and the class, never the parameters")
        void initFailureTurnsFeatureOff() {
            engine.replace(FlagDocument.parse(BROKEN, "[]"));
            engine.replace(FlagDocument.parse(BROKEN, "[]"));

            for (String uid : List.of("no-list", "not-a-strategy", "no-expression", "no-servers", "bad-holiday")) {
                assertThat(engine.isOn(uid, U1)).as(uid).contains(false);
            }
            assertThat(warnings()).hasSize(5).allSatisfy(event -> assertThat(event.getFormattedMessage())
                    .startsWith("Flag strategy not configurable, the feature is off: feature=")
                    .doesNotContain("20152"));
            assertThat(warnings()).anySatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("feature=no-list").contains("strategy=org.ff4j.strategy.WhiteListStrategy"));
        }
    }

    @Nested
    @DisplayName("office hours")
    class OfficeHours {

        private static final ZoneId DHAKA = ZoneId.of("Asia/Dhaka");

        /** ff4j 3.0.0's test-strategy-officehour.xml. */
        private static final Map<String, String> FF4J_OFFICE = Map.of(
                "monday", "08:00-12:00,13:30-18:00", "tuesday", "08:00-12:00,13:30-18:00",
                "wednesday", "08:00-12:00,13:30-18:00", "thursday", "08:00-12:00,13:30-18:00",
                "friday", "08:00-12:00,13:30-18:00", "saturday", "10:00-19:00", "sunday", "",
                "publicHolidays", "2015-01-01,2015-05-01,2015-12-25",
                "specialOpenings", "[08:00-12:00]@2015-01-01;[08:00-12:00]@2015-01-02");

        private static FlagDocument office(String uid, Map<String, String> params) {
            return doc(new Feature(uid, true, null, null, null,
                    new FlagDocument.DeferredStrategy(OfficeHourStrategy.class.getName(), params)));
        }

        private static Optional<Boolean> at(Instant instant, ZoneId zone, Map<String, String> params) {
            FlagEngine local = new FlagEngine(Clock.fixed(instant, zone));
            local.replace(office("first", params));
            return local.isOn("first", U1);
        }

        @ParameterizedTest(name = "{0} -> {1}")
        @CsvSource({
            // mondays, saturday, sunday, a public holiday (ff4j's OfficeHourStrategyTest)
            "2015-03-09T05:00, false", "2015-03-09T09:00, true", "2015-03-09T13:00, false",
            "2015-03-09T17:00, true", "2015-03-09T20:00, false",
            "2015-03-14T05:00, false", "2015-03-14T11:00, true", "2015-03-14T20:00, false",
            "2015-03-15T05:00, false", "2015-03-15T09:00, false", "2015-03-15T13:00, false", "2015-03-15T17:00, false",
            "2015-12-25T05:00, false", "2015-12-25T09:00, false", "2015-12-25T13:00, false", "2015-12-25T17:00, false",
            // special openings win over a holiday and over the week
            "2015-01-01T05:00, false", "2015-01-01T11:00, true", "2015-01-01T14:00, false",
            "2015-01-02T05:00, false", "2015-01-02T11:00, true", "2015-01-02T14:00, false"
        })
        @DisplayName("keep ff4j's semantics (ff4j's own OfficeHourStrategyTest cases), in the clock's zone")
        void officeHoursFollowFf4jSemantics(LocalDateTime local, boolean open) {
            assertThat(at(local.atZone(DHAKA).toInstant(), DHAKA, FF4J_OFFICE)).contains(open);
        }

        @Test
        @DisplayName("read hours, day and date in the clock's zone, never the JVM's")
        void officeHoursUseTheClockZone() {
            Instant mondayThreeUtc = Instant.parse("2015-03-09T03:00:00Z");   // 09:00 in Dhaka
            Map<String, String> mornings = Map.of("monday", "08:00-12:00");
            assertThat(at(mondayThreeUtc, DHAKA, mornings)).contains(true);
            assertThat(at(mondayThreeUtc, ZoneOffset.UTC, mornings)).contains(false);

            Instant mondayEightPmUtc = Instant.parse("2015-03-09T20:00:00Z");   // Tuesday 05:00 in Tokyo
            Map<String, String> allDayButHoliday = Map.of("monday", "00:00-23:59", "tuesday", "00:00-23:59",
                    "publicHolidays", "2015-03-10");
            assertThat(at(mondayEightPmUtc, ZoneOffset.UTC, allDayButHoliday)).contains(true);
            assertThat(at(mondayEightPmUtc, ZoneId.of("Asia/Tokyo"), allDayButHoliday)).contains(false);
        }

        @Test
        @DisplayName("close on a holiday whatever the JVM's format locale writes digits with")
        void holidaysIgnoreTheDefaultLocale() {
            Locale original = Locale.getDefault(Locale.Category.FORMAT);
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("bn-BD"));
            try {
                // Guard: this locale really writes dates with non-ASCII digits
                assertThat(new SimpleDateFormat("yyyy").format(new Date(0))).doesNotContain("1970");

                Instant christmasNine = LocalDateTime.parse("2015-12-25T09:00").atZone(DHAKA).toInstant();
                assertThat(at(christmasNine, DHAKA, FF4J_OFFICE)).contains(false);
                Instant specialEleven = LocalDateTime.parse("2015-01-02T11:00").atZone(DHAKA).toInstant();
                assertThat(at(specialEleven, DHAKA, FF4J_OFFICE)).contains(true);
            } finally {
                Locale.setDefault(Locale.Category.FORMAT, original);
            }
        }

        @Test
        @DisplayName("swap bounds given in the wrong order, as ff4j's HourInterval does")
        void reversedBoundsAreSwapped() {
            assertThat(at(LocalDateTime.parse("2015-03-09T13:00").atZone(DHAKA).toInstant(), DHAKA,
                    Map.of("monday", "18:00-12:00"))).contains(true);
        }

        @ParameterizedTest(name = "{0}={1}")
        @CsvSource(delimiter = '|', value = {
            "publicHolidays|20152-01-xx01,2015-05-01,2015-12-25",
            "specialOpenings|[08:00-12:00]@2015@-01-01;[08:00-12:00]@2015-01-02",
            "specialOpenings|[08:00-12:00]@2ss015-01-01;[08:00-12:00]@2015-01-02",
            "monday|ksqjhdsqkjhdlh"
        })
        @DisplayName("parameters ff4j refuses make the feature off, even inside open hours (ff4j's own invalid cases)")
        void invalidParametersTurnOff(String name, String value) {
            Map<String, String> params = new HashMap<>(Map.of("monday", "00:00-23:59"));
            params.put(name, value);

            assertThat(at(Instant.parse("2015-03-09T03:00:00Z"), DHAKA, Map.of("monday", "00:00-23:59")))
                    .contains(true);
            assertThat(at(Instant.parse("2015-03-09T03:00:00Z"), DHAKA, params)).contains(false);
            assertThat(warnings()).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                    .contains("feature=first").contains("strategy=" + OfficeHourStrategy.class.getName()));
        }

        @Test
        @DisplayName("two office-hour features checked by many threads during replaces always answer right")
        void officeHoursAreThreadSafe() throws Exception {
            // Given: Monday 10:00 in Dhaka; ff4j's own instances, swapped for the engine's at replace
            FlagEngine local = new FlagEngine(Clock.fixed(Instant.parse("2015-03-09T04:00:00Z"), DHAKA));
            FlagDocument first = twoOffices();
            FlagDocument second = twoOffices();
            local.replace(first);
            AtomicInteger wrong = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(9);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<?>> running = new ArrayList<>();
                for (int t = 0; t < 8; t++) {
                    running.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < 2_000; i++) {
                            if (!local.isOn("open", U1).equals(Optional.of(true))
                                    || !local.isOn("closed", U1).equals(Optional.of(false))) {
                                wrong.incrementAndGet();
                            }
                        }
                        return null;
                    }));
                }
                running.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        local.replace(i % 2 == 0 ? second : first);
                    }
                    return null;
                }));

                // When
                start.countDown();
                for (Future<?> task : running) {
                    task.get(30, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            // Then
            assertThat(wrong).hasValue(0);
        }

        private static FlagDocument twoOffices() {
            return doc(new Feature("open", true, null, null, null, ff4jOffice("open", "08:00-12:00")),
                    new Feature("closed", true, null, null, null, ff4jOffice("closed", "13:00-14:00")));
        }

        private static OfficeHourStrategy ff4jOffice(String uid, String monday) {
            OfficeHourStrategy strategy = new OfficeHourStrategy();
            strategy.init(uid, Map.of("monday", monday, "publicHolidays", "2015-12-25",
                    "specialOpenings", "[08:00-09:00]@2015-12-24"));
            return strategy;
        }
    }

    @Nested
    @DisplayName("permissions")
    class Permissions {

        @Test
        @DisplayName("a permission narrows the feature to callers with that role; anonymous is off")
        void permissionNarrowsByRole() {
            engine.replace(doc(new Feature("notes", true, null, null, List.of("DOCTOR"))));

            assertThat(engine.isOn("notes", A_DOCTOR)).contains(true);
            assertThat(engine.isOn("notes", A_PATIENT)).contains(false);
            assertThat(engine.isOn("notes", ANONYMOUS)).contains(false);
        }
    }

    @Nested
    @DisplayName("tenant override (P51, R11)")
    class TenantOverride {

        private static final Caller ALPHA = new Caller("u1", Set.of(), "alpha");
        private static final Caller BETA = new Caller("u2", Set.of(), "beta");

        private FlagDocument with(Map<String, String> properties, Feature... features) {
            Map<String, Feature> byUid = new LinkedHashMap<>();
            for (Feature feature : features) {
                byUid.put(feature.getUid(), feature);
            }
            return new FlagDocument(byUid, properties);
        }

        @Test
        @DisplayName("tenant.<slug>.<feature>=false switches a feature that is on off for that tenant only")
        void tenantPropertyOverridesGlobalOn() {
            engine.replace(with(Map.of("tenant.beta.x", "false"), new Feature("x", true)));

            assertThat(engine.isOn("x", BETA)).contains(false);
            assertThat(engine.isOn("x", ALPHA)).contains(true);
        }

        @Test
        @DisplayName("tenant.<slug>.<feature>=true switches a feature that is off on for that tenant only")
        void tenantPropertyOverridesGlobalOff() {
            engine.replace(with(Map.of("tenant.beta.x", "TRUE"), new Feature("x", false)));

            assertThat(engine.isOn("x", BETA)).contains(true);
            assertThat(engine.isOn("x", ALPHA)).contains(false);
            assertThat(engine.isOn("x", U1)).as("a caller with no tenant").contains(false);
        }

        @Test
        @DisplayName("another tenant keeps the global state")
        void otherTenantKeepsGlobal() {
            engine.replace(with(Map.of("tenant.beta.x", "false", "tenant.beta.y", "true"),
                    new Feature("x", true), new Feature("y", false)));

            assertThat(engine.isOn("x", ALPHA)).contains(true);
            assertThat(engine.isOn("y", ALPHA)).contains(false);
        }

        @Test
        @DisplayName("a caller with no tenant, or an anonymous one, keeps the global state")
        void noTenantKeepsGlobal() {
            engine.replace(with(Map.of("tenant.beta.x", "false"), new Feature("x", true)));

            assertThat(engine.isOn("x", U1)).contains(true);
            assertThat(engine.isOn("x", ANONYMOUS)).contains(true);
        }

        @Test
        @DisplayName("a value that is not true or false keeps the global state")
        void unparsableValueKeepsGlobal() {
            engine.replace(with(Map.of("tenant.beta.x", "maybe", "tenant.beta.y", ""),
                    new Feature("x", true), new Feature("y", false)));

            assertThat(engine.isOn("x", BETA)).contains(true);
            assertThat(engine.isOn("y", BETA)).contains(false);
        }

        @Test
        @DisplayName("the override applies only to a feature the snapshot holds")
        void absentFeatureStaysEmpty() {
            engine.replace(with(Map.of("tenant.beta.x", "true")));

            assertThat(engine.isOn("x", BETA)).isEmpty();
        }

        @Test
        @DisplayName("local flags (no flags server) keep another service's override as a property, and it changes nothing")
        void localFlagsKeepAForeignOverrideThatChangesNothing() {
            FlagsProperties local = new FlagsProperties(false, null, Duration.ofSeconds(10), Map.of(
                    "meds.rounding", "true",
                    "tenant.beta.meds.rounding", "false",
                    "tenant.beta.billing.export", "false"));

            engine.replace(local.localFlags());

            assertThat(engine.isOn("meds.rounding", BETA)).as("an override of this service's feature").contains(false);
            assertThat(engine.isOn("meds.rounding", ALPHA)).contains(true);
            assertThat(engine.isOn("billing.export", BETA)).as("another service's feature is no feature here").isEmpty();
            assertThat(engine.property("tenant.beta.billing.export")).as("kept: local flags have no group to filter by")
                    .contains("false");
        }

        @Test
        @DisplayName("true replaces only the on/off state: permissions and strategy still narrow the feature")
        void trueStillRunsPermissionsAndStrategy() {
            engine.replace(with(Map.of("tenant.beta.p", "true", "tenant.beta.s", "true"),
                    new Feature("p", false, null, null, List.of("DOCTOR")),
                    new Feature("s", false, null, null, null, new WhiteListStrategy("someone-else"))));

            assertThat(engine.isOn("p", new Caller("d1", Set.of("DOCTOR"), "beta"))).contains(true);
            assertThat(engine.isOn("p", new Caller("p1", Set.of("PATIENT"), "beta"))).contains(false);
            assertThat(engine.isOn("p", new Caller("d1", Set.of("DOCTOR"), "alpha"))).contains(false);
            assertThat(engine.isOn("s", BETA)).contains(false);
            assertThat(engine.isOn("s", new Caller("someone-else", Set.of(), "beta"))).contains(true);
        }

        @Test
        @DisplayName("true evaluates an expression over the other features' real state: a referenced feature that is off stays off")
        void trueExpressionReadsAReferencedFeatureThatIsOff() {
            engine.replace(with(Map.of("tenant.beta.a", "true", "tenant.beta.d", "true"),
                    new Feature("a", false, null, null, null, new ExpressionFlipStrategy("a", "b")),
                    new Feature("b", false),
                    new Feature("c", false, null, null, null, new WhiteListStrategy("u2")),
                    new Feature("d", false, null, null, null, new ExpressionFlipStrategy("d", "c"))));

            assertThat(engine.isOn("a", BETA)).as("b is off everywhere, so a's rule is not met").contains(false);
            assertThat(engine.isOn("d", BETA)).as("c is off, so its whitelist is never asked").contains(false);
            assertThat(engine.isOn("b", BETA)).contains(false);
        }

        @Test
        @DisplayName("true evaluates an expression over the other features' real state: a referenced feature that is on counts")
        void trueExpressionReadsAReferencedFeatureThatIsOn() {
            engine.replace(with(Map.of("tenant.beta.a", "true"),
                    new Feature("a", false, null, null, null, new ExpressionFlipStrategy("a", "b")),
                    new Feature("b", true)));

            assertThat(engine.isOn("a", BETA)).as("b is on, so a's rule is met").contains(true);
            assertThat(engine.isOn("a", ALPHA)).as("no override: a is off").contains(false);
        }

        @Test
        @DisplayName("inside an expression another feature reads its global state, not the tenant's override of it")
        void expressionIgnoresTheTenantsOverrideOfAnotherFeature() {
            engine.replace(with(Map.of("tenant.beta.a", "true", "tenant.beta.b", "true"),
                    new Feature("a", false, null, null, null, new ExpressionFlipStrategy("a", "b")),
                    new Feature("b", false)));

            assertThat(engine.isOn("b", BETA)).contains(true);
            assertThat(engine.isOn("a", BETA)).as("b is off globally").contains(false);
        }

        @Test
        @DisplayName("the override never changes what a later call without it sees, nor the feature's own state")
        void overrideLeavesTheSnapshotAlone() {
            engine.replace(with(Map.of("tenant.beta.x", "true"), new Feature("x", false)));

            assertThat(engine.isOn("x", BETA)).contains(true);
            assertThat(engine.isOn("x", ALPHA)).contains(false);
            assertThat(engine.isOn("x", BETA)).contains(true);
            assertThat(engine.isOn("x", null)).contains(false);
        }

        @Test
        @DisplayName("the property name and its value parser")
        void propertyNameAndParse() {
            assertThat(TenantFlagProperty.name("north-clinic", "route.GET./x")).isEqualTo("tenant.north-clinic.route.GET./x");
            assertThat(TenantFlagProperty.parse("true")).contains(true);
            assertThat(TenantFlagProperty.parse("False")).contains(false);
            assertThat(TenantFlagProperty.parse("1")).isEmpty();
            assertThat(TenantFlagProperty.parse(null)).isEmpty();
        }

        @Test
        @DisplayName("the feature a property name overrides: tenant.<slug>.<feature>, nothing for any other name")
        void featureOfPropertyName() {
            assertThat(TenantFlagProperty.featureOf("tenant.north-clinic.route.GET./x")).contains("route.GET./x");
            assertThat(TenantFlagProperty.featureOf(TenantFlagProperty.name("beta", "meds.rounding")))
                    .contains("meds.rounding");
            assertThat(TenantFlagProperty.featureOf("meds.rounding")).isEmpty();
            assertThat(TenantFlagProperty.featureOf("tenant.beta")).isEmpty();
            assertThat(TenantFlagProperty.featureOf("tenant.beta.")).isEmpty();
            assertThat(TenantFlagProperty.featureOf("tenant..meds.rounding")).isEmpty();
            assertThat(TenantFlagProperty.featureOf(null)).isEmpty();
            assertThat(TenantFlagProperty.isOverride("tenant.beta.meds.rounding")).isTrue();
            assertThat(TenantFlagProperty.isOverride("meds.tenant.x")).isFalse();
            assertThat(TenantFlagProperty.isOverride(null)).isFalse();
        }
    }

    @Nested
    @DisplayName("replace()")
    class Replace {

        @AfterEach
        void forget() {
            ReplacingStrategy.engine = null;
            ReplacingStrategy.next = null;
            ReplacingStrategy.seenInside = null;
        }

        @Test
        @DisplayName("swaps the whole snapshot: a call in flight ends on the old one, every later read sees the new")
        void replaceIsAtomic() {
            // Given: doc1 has the marker on and a feature whose strategy swaps in doc2 mid-evaluation
            FlagDocument doc2 = doc(new Feature("marker", false));
            FlagDocument doc1 = doc(new Feature("marker", true),
                    new Feature("trigger", true, null, null, null, new ReplacingStrategy()));
            ReplacingStrategy.engine = engine;
            ReplacingStrategy.next = doc2;
            engine.replace(doc1);

            // When & Then: the call in flight reads the marker from doc1
            assertThat(engine.isOn("trigger", U1)).contains(true);
            assertThat(ReplacingStrategy.seenInside).contains(false);
            assertThat(engine.isOn("marker", U1)).contains(false);
            assertThat(engine.isOn("trigger", U1)).isEmpty();
        }
    }

    @Nested
    @DisplayName("parse()")
    class Parse {

        @Test
        @DisplayName("reads /ff4j/store/features and /ff4j/propertyStore/properties as ff4j-webapi 3.0.0 writes them")
        void parseReadsFf4jWebapiJson() {
            FlagDocument document = fixtureDocument();

            assertThat(document.features()).containsOnlyKeys(
                    "route.GET./api/v1/meds/patient/readings", "route.POST./api/v1/meds/doctor/notes",
                    "meds.beta", "meds.rollout", "meds.a", "meds.b", "meds.a-and-b", "meds.custom", "meds.dark");
            Feature notes = document.features().get("route.POST./api/v1/meds/doctor/notes");
            assertThat(notes.isEnable()).isTrue();
            assertThat(notes.getGroup()).isEqualTo("meds");
            assertThat(notes.getPermissions()).containsExactly("DOCTOR");
            Feature beta = document.features().get("meds.beta");
            assertThat(beta.getFlippingStrategy()).isInstanceOf(WhiteListStrategy.class);
            assertThat(beta.getFlippingStrategy().getInitParams()).containsEntry("grantedClients", "u1");
            assertThat(document.features().get("meds.dark").isEnable()).isFalse();
            assertThat(document.properties()).containsExactly(
                    Map.entry("meds.appointment.cancellation", "refund"), Map.entry("meds.page-size", "20"));
        }

        @Test
        @DisplayName("reads GET /ff4j/store/groups/{group}, which writes nulls and escaped slashes")
        void parseReadsGroupEndpointJson() {
            FlagDocument document = FlagDocument.parse(fixture("features-group.json"), "[]");

            assertThat(document.features()).hasSize(9).containsKey("route.GET./api/v1/meds/patient/readings");
            assertThat(document.features().get("meds.a").getFlippingStrategy()).isNull();
            assertThat(document.properties()).isEmpty();
        }

        @Test
        @DisplayName("an empty document has no features and no properties")
        void emptyHasNothing() {
            engine.replace(FlagDocument.empty());

            assertThat(engine.isOn("route.GET./x", U1)).isEmpty();
            assertThat(engine.property("meds.appointment.cancellation")).isEmpty();
        }

        @Test
        @DisplayName("a property is read back as its string value")
        void propertyReadsTheValue() {
            engine.replace(fixtureDocument());

            assertThat(engine.property("meds.appointment.cancellation")).contains("refund");
            assertThat(engine.property("meds.page-size")).contains("20");
        }
    }

    /** Swaps in the next document while a check is running, then reads the marker both ways. */
    public static class ReplacingStrategy extends AbstractFlipStrategy {

        static FlagEngine engine;
        static FlagDocument next;
        static Optional<Boolean> seenInside;

        @Override
        public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
            engine.replace(next);
            seenInside = engine.isOn("marker", U1);
            return store.read("marker").isEnable();
        }
    }

    /**
     * Networking unavailable: every connection java.net would open asks here first, and fails. It
     * replaces the JVM-wide default {@link ProxySelector} for the test's duration, so it is only sound
     * while tests run one at a time (the kit runs JUnit sequentially).
     */
    private static final class RefusingProxySelector extends ProxySelector {

        private final AtomicInteger attempts = new AtomicInteger();

        @Override
        public List<Proxy> select(URI uri) {
            attempts.incrementAndGet();
            throw new UncheckedIOException(new IOException("networking is unavailable in this test"));
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException e) {
            attempts.incrementAndGet();
        }
    }
}
