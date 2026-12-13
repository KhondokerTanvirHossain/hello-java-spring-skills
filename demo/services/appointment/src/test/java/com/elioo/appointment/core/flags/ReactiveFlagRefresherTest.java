package com.elioo.appointment.core.flags;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.openfeature.sdk.Client;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

/**
 * The reactive refresher (P41, spec §5.1–§5.2) against WireMock serving ff4j-webapi 3.0.0's own
 * JSON ({@code src/test/resources/flags/}) under the service's group: a fetch replaces the snapshot,
 * even when empty; a failure keeps it with one WARN and one INFO on recovery, and counts on the
 * meters; the properties are asked for the service only, and their failure does not stop the group
 * (F96); it runs on its own scheduler, never an event loop, over its own pool of one connection;
 * disabled, only {@code elioo.flags.local.*} apply.
 */
@DisplayName("Reactive flag refresher")
class ReactiveFlagRefresherTest {

    private static final String SERVICE = "meds";
    private static final String GROUP = "/ff4j/store/groups/meds";
    private static final String PROPERTIES = "/ff4j/propertyStore/properties?service=meds";
    private static final String SWITCH = "meds.appointment.cancellation";
    private static final Duration WAIT = Duration.ofSeconds(5);

    /** Stands for whatever an error or malformed body may carry; it must never reach a log line. */
    private static final String BODY_MARKER = "body-marker-patient-diagnosis";

    private static final WireMockServer FF4J =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ClockConfig.class, FeatureFlagsConfig.class)
            // The route gate in FeatureFlagsConfig answers a switched-off route through it.
            .withBean(SecurityErrorWriter.class,
                    () -> new SecurityErrorWriter(Clock.systemUTC(), JsonMapper.builder().build(), "https://example.org/errors/"))
            .withPropertyValues(
                    "spring.application.name=" + SERVICE,
                    "elioo.flags.refresh-interval=1h",
                    "elioo.flags.server.connect-timeout=1s",
                    "elioo.flags.server.response-timeout=1s");

    private final Logger updaterLog = (Logger) LoggerFactory.getLogger(FlagSnapshotUpdater.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeAll
    static void start() {
        FF4J.start();
    }

    @AfterAll
    static void stop() {
        FF4J.stop();
    }

    @BeforeEach
    void reset() {
        FF4J.resetAll();
        logged.start();
        updaterLog.addAppender(logged);
    }

    @AfterEach
    void detach() {
        updaterLog.detachAppender(logged);
    }

    private static String fixture(String name) {
        try (InputStream in = ReactiveFlagRefresherTest.class.getResourceAsStream("/flags/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void serve(String groupJson, String propertiesJson) {
        FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(groupJson)));
        FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson(propertiesJson)));
    }

    private static void serveFixtures() {
        serve(fixture("features-group.json"), fixture("properties.json"));
    }

    /** How the group fixture writes a feature's uid and its on/off state. */
    private static String enabled(String uid, boolean enable) {
        return "{\"uid\":\"" + uid + "\",\"enable\":" + enable;
    }

    /** The group fixture with {@code uid} (on in it) switched off. */
    private static String switchedOff(String uid) {
        return fixture("features-group.json").replace(enabled(uid, true), enabled(uid, false));
    }

    private static FlagsProperties properties(String token, Duration responseTimeout, Duration interval) {
        return new FlagsProperties(true, new FlagsProperties.Server(FF4J.baseUrl(), token, Duration.ofMillis(200),
                responseTimeout), interval, Map.of());
    }

    /** A refresher that is not started: the test drives each fetch with {@code refreshOnce()}. */
    private static void withRefresher(FlagsProperties properties, FlagSnapshotUpdater updater, RefresherTest test)
            throws Exception {
        ReactiveFlagRefresher refresher = new ReactiveFlagRefresher(properties, SERVICE, updater);
        try {
            test.run(refresher);
        } finally {
            refresher.stop();
            refresher.destroy();
        }
    }

    private interface RefresherTest {
        void run(ReactiveFlagRefresher refresher) throws Exception;
    }

    private static void refresh(ReactiveFlagRefresher refresher) {
        refresher.refreshOnce().block(WAIT);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition met within 5 s").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    /** An updater that records the thread of every successful refresh. */
    private static FlagSnapshotUpdater recording(FlagEngine engine, List<Thread> threads) {
        return new FlagSnapshotUpdater(engine) {
            @Override
            public void succeeded(FlagDocument document) {
                threads.add(Thread.currentThread());
                super.succeeded(document);
            }
        };
    }

    private List<ILoggingEvent> events(Level level) {
        return logged.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    @Test
    @DisplayName("the first fetch, right after startup, replaces the snapshot with the service's group and properties")
    void fetchReplacesSnapshot() {
        serveFixtures();
        runner.withPropertyValues("elioo.flags.enabled=true", "elioo.flags.server.base-url=" + FF4J.baseUrl())
                .run(context -> {
                    Client client = context.getBean(Client.class);
                    await(() -> client.getBooleanValue("meds.a", false));

                    assertThat(client.getBooleanValue("meds.dark", true)).isFalse();
                    assertThat(client.getStringValue(SWITCH, "plain")).isEqualTo("refund");
                    assertThat(context.getBean(FlagEngine.class)
                            .isOn("route.GET./api/v1/meds/patient/readings", null)).contains(true);
                    FF4J.verify(getRequestedFor(urlEqualTo(GROUP)));
                    FF4J.verify(0, getRequestedFor(urlEqualTo("/ff4j/store/features")));
                });
    }

    @Test
    @DisplayName("only the service's own properties (<service>.*) are kept from the shared property store")
    void onlyTheServicesPropertiesAreKept() throws Exception {
        serve(fixture("features-group.json"), """
                [ { "name" : "meds.page-size", "value" : "20" }, { "name" : "billing.page-size", "value" : "50" } ]
                """);
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    refresh(refresher);

                    assertThat(engine.property("meds.page-size")).contains("20");
                    assertThat(engine.property("billing.page-size")).isEmpty();
                });
    }

    @Test
    @DisplayName("an empty fetch (the group's 404 for no feature left, no properties) replaces the snapshot")
    void emptyFetchReplacesSnapshot() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);
                    assertThat(engine.isOn("meds.a", null)).contains(true);

                    FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(aResponse().withStatus(404)
                            .withHeader("Content-Type", "text/plain").withBody("Group meds does not exist")));
                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson("[]")));
                    refresh(refresher);
                    refresh(refresher);

                    assertThat(engine.isOn("meds.a", null)).isEmpty();
                    assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                            .filteredOn(line -> line.startsWith("Flag group"))
                            .containsExactly("Flag group not on the server, read as no features: group=meds");
                    assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                            .noneMatch(line -> line.contains("does not exist"));
                    assertThat(engine.property(SWITCH)).isEmpty();
                    assertThat(events(Level.WARN)).isEmpty();
                });
    }

    @Test
    @DisplayName("500, malformed JSON and a timeout keep the last snapshot with one WARN; one INFO when 200 is back")
    void failureKeepsLastSnapshotAndLogsOnce() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofMillis(300), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);
                    logged.list.clear();

                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(aResponse().withStatus(500)
                            .withHeader("Content-Type", "text/plain").withBody(BODY_MARKER)));
                    refresh(refresher);
                    assertThat(engine.isOn("meds.a", null)).as("after a 500").contains(true);

                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson("[ { \"name\" : \"" + BODY_MARKER)));
                    refresh(refresher);
                    assertThat(engine.isOn("meds.a", null)).as("after malformed JSON").contains(true);

                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson(fixture("properties.json"))
                            .withFixedDelay(1500)));
                    long start = System.nanoTime();
                    refresh(refresher);
                    assertThat(Duration.ofNanos(System.nanoTime() - start)).as("the fetch gives up at its timeout")
                            .isLessThan(Duration.ofMillis(1400));
                    assertThat(engine.property(SWITCH)).as("after a timeout").contains("refund");

                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).contains("HTTP_500"));

                    serveFixtures();
                    refresh(refresher);
                    assertThat(events(Level.INFO)).singleElement().satisfies(info ->
                            assertThat(info.getFormattedMessage()).contains("recovered"));
                    assertThat(events(Level.WARN)).hasSize(1);
                    assertThat(logged.list).allSatisfy(event -> {
                        assertThat(event.getThrowableProxy()).as("no stack trace, no exception message").isNull();
                        assertThat(event.getFormattedMessage()).doesNotContain(BODY_MARKER).doesNotContain("/ff4j/");
                    });
                });
    }

    @Test
    @DisplayName("a changed value logs one INFO line, name old -> new; an unchanged refresh logs none")
    void changedValueLogsOnce() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);
                    logged.list.clear();

                    serve(fixture("features-group.json").replace("{\"uid\":\"meds.dark\",\"enable\":false",
                            "{\"uid\":\"meds.dark\",\"enable\":true").replace("\"weight\":\"0.5\"", "\"weight\":\"0.75\""),
                            fixture("properties.json").replace("\"value\" : \"refund\"", "\"value\" : \"plain\""));
                    refresh(refresher);
                    refresh(refresher);

                    assertThat(engine.property(SWITCH)).contains("plain");
                    assertThat(engine.isOn("meds.dark", null)).contains(true);
                    assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage).containsExactlyInAnyOrder(
                            "Flag changed: flag=" + SWITCH + ", refund -> plain",
                            "Flag changed: flag=meds.dark, off -> on",
                            "Flag changed: flag=meds.rollout, on (PonderationStrategy) -> on (PonderationStrategy, params changed)");
                    assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                            .noneMatch(line -> line.contains("0.75"));
                });
    }

    @Test
    @DisplayName("with a token, both calls carry Authorization: Bearer <token>")
    void tokenSentAsBearer() throws Exception {
        serveFixtures();
        withRefresher(properties("s3cret", Duration.ofSeconds(10), Duration.ofHours(1)),
                new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), refresher -> {
                    refresh(refresher);

                    FF4J.verify(getRequestedFor(urlEqualTo(GROUP)).withHeader("Authorization", equalTo("Bearer s3cret")));
                    FF4J.verify(getRequestedFor(urlEqualTo(PROPERTIES))
                            .withHeader("Authorization", equalTo("Bearer s3cret")));
                });
    }

    @Test
    @DisplayName("without a token, no Authorization header is sent")
    void noTokenNoHeader() throws Exception {
        serveFixtures();
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)),
                new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), refresher -> {
                    refresh(refresher);

                    FF4J.verify(getRequestedFor(urlEqualTo(GROUP)).withoutHeader("Authorization"));
                    FF4J.verify(getRequestedFor(urlEqualTo(PROPERTIES)).withoutHeader("Authorization"));
                });
    }

    @Test
    @DisplayName("started, it refreshes on its own scheduler every interval, never an event loop, and stops")
    void refreshNeverOnRequestThread() throws Exception {
        serveFixtures();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        List<Boolean> nonBlocking = new CopyOnWriteArrayList<>();
        FlagSnapshotUpdater recording = new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())) {
            @Override
            public void succeeded(FlagDocument document) {
                threads.add(Thread.currentThread());
                nonBlocking.add(Schedulers.isInNonBlockingThread());
                super.succeeded(document);
            }
        };
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofMillis(50)), recording, refresher -> {
            refresher.start();
            await(() -> threads.size() >= 2);
            refresher.stop();

            assertThat(refresher.isRunning()).isFalse();
            assertThat(nonBlocking).containsOnly(false);
            assertThat(threads).allSatisfy(thread -> {
                assertThat(thread.getName()).startsWith(ReactiveFlagRefresher.POOL_NAME)
                        .doesNotStartWith("reactor-http").doesNotContain("nio").doesNotContain("epoll");
                assertThat(thread).isNotSameAs(Thread.currentThread());
            });
            int after = threads.size();
            Thread.sleep(200);
            assertThat(threads).as("no refresh after stop").hasSizeLessThanOrEqualTo(after + 1);
        });
    }

    @Test
    @DisplayName("its own pool is named elioo-flags, with one connection and one pending slot")
    void poolIsNamedAndSized() throws Exception {
        serveFixtures();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        try {
            withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)),
                    new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), refresher -> {
                        refresh(refresher);

                        assertThat(refresher.connectionProvider().name()).isEqualTo("elioo-flags");
                        assertThat(refresher.connectionProvider().maxConnections()).isEqualTo(1);
                        Gauge max = registry.find("reactor.netty.connection.provider.max.connections")
                                .tag("name", "elioo-flags").gauge();
                        Gauge pending = registry.find("reactor.netty.connection.provider.max.pending.connections")
                                .tag("name", "elioo-flags").gauge();
                        assertThat(max).isNotNull();
                        assertThat(max.value()).isEqualTo(1.0);
                        assertThat(pending).isNotNull();
                        assertThat(pending.value()).isEqualTo(1.0);
                    });
        } finally {
            Metrics.removeRegistry(registry);
        }
    }

    @Test
    @DisplayName("a 404 from the properties and the group (a wrong base URL) fails the fetch: one WARN HTTP_404, nothing loaded")
    void wrongBaseUrlFailsWithHttp404() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        FlagsProperties wrong = new FlagsProperties(true, new FlagsProperties.Server(FF4J.baseUrl() + "/wrong", null,
                Duration.ofMillis(200), Duration.ofSeconds(1)), Duration.ofHours(1), Map.of());
        withRefresher(wrong, new FlagSnapshotUpdater(engine), refresher -> {
            refresh(refresher);

            assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                    assertThat(warn.getFormattedMessage()).endsWith("error=HTTP_404"));
            assertThat(engine.isOn("meds.a", null)).isEmpty();
            FF4J.verify(getRequestedFor(urlEqualTo("/wrong" + GROUP)));
        });
    }

    @Test
    @DisplayName("the properties are asked for the service only: ?service=<spring.application.name>")
    void propertiesAskedForTheService() throws Exception {
        serveFixtures();
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)),
                new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), refresher -> {
                    refresh(refresher);

                    FF4J.verify(1, getRequestedFor(urlPathEqualTo("/ff4j/propertyStore/properties"))
                            .withQueryParam("service", equalTo(SERVICE)));
                    FF4J.verify(0, getRequestedFor(urlEqualTo("/ff4j/propertyStore/properties")));
                });
    }

    @Test
    @DisplayName("a failed properties call still lands the group's switch-offs, never a switch-on; counted, one WARN")
    void propertiesFailureLandsOnlySwitchOffs() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FlagSnapshotUpdater updater = new FlagSnapshotUpdater(engine, new FlagRefreshMetrics(registry, Clock.systemUTC()));
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), updater, refresher -> {
            serveFixtures();
            refresh(refresher);
            assertThat(engine.isOn("meds.a", null)).contains(true);
            assertThat(engine.isOn("meds.dark", null)).contains(false);

            FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(aResponse().withStatus(500)
                    .withHeader("Content-Type", "text/plain").withBody(BODY_MARKER)));
            FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(switchedOff("meds.a")
                    .replace(enabled("meds.dark", false), enabled("meds.dark", true)))));
            refresh(refresher);

            assertThat(engine.isOn("meds.a", null)).as("the kill switch landed").contains(false);
            assertThat(engine.isOn("meds.dark", null)).as("never switched on with old properties").contains(false);
            assertThat(engine.property(SWITCH)).as("the last properties kept").contains("refund");
            assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                    assertThat(warn.getFormattedMessage()).endsWith("error=HTTP_500"));
            assertThat(registry.get("elioo.flags.refresh.failures").tag("error", "HTTP_500").counter().count())
                    .isEqualTo(1.0);
            assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(line -> line.contains(BODY_MARKER));
        });
    }

    @Test
    @DisplayName("the client's response timeout counts as TIMEOUT, as the call's deadline does")
    void responseTimeoutIsTimeout() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FlagSnapshotUpdater updater = new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC()),
                new FlagRefreshMetrics(registry, Clock.systemUTC()));
        // A response timeout of 300 ms fires before the call's deadline (connect 200 ms + 300 ms).
        withRefresher(properties(null, Duration.ofMillis(300), Duration.ofHours(1)), updater, refresher -> {
            FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(fixture("features-group.json"))));
            FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson(fixture("properties.json"))
                    .withFixedDelay(1500)));
            refresh(refresher);

            assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                    assertThat(warn.getFormattedMessage()).endsWith("error=TIMEOUT"));
            assertThat(registry.get("elioo.flags.refresh.failures").tag("error", "TIMEOUT").counter().count())
                    .isEqualTo(1.0);
        });
    }

    @Test
    @DisplayName("a group 404 after a failed properties call is a failure, never \"no feature left\": the snapshot kept")
    void groupNotFoundAfterPropertiesFailureKeepsTheSnapshot() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);

                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(aResponse().withStatus(503)));
                    FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(aResponse().withStatus(404)));
                    refresh(refresher);

                    assertThat(engine.isOn("meds.a", null)).contains(true);
                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).endsWith("error=HTTP_503"));
                    assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                            .noneMatch(line -> line.startsWith("Flag group"));
                });
    }

    @Test
    @DisplayName("a group answer that does not parse after a failed properties call reports the properties' failure")
    void unreadableGroupAfterPropertiesFailureReportsTheProperties() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);

                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(aResponse().withStatus(503)));
                    FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson("{ \"" + BODY_MARKER + "\" }")));
                    refresh(refresher);

                    assertThat(engine.isOn("meds.a", null)).contains(true);
                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).endsWith("error=HTTP_503"));
                });
    }

    @Test
    @DisplayName("before any properties have loaded, a failed properties call loads nothing, the group neither")
    void firstLoadNeedsTheProperties() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(fixture("features-group.json"))));
                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(aResponse().withStatus(500)));
                    refresh(refresher);

                    assertThat(engine.isOn("meds.a", null)).isEmpty();
                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).endsWith("error=HTTP_500"));

                    serveFixtures();
                    refresh(refresher);
                    assertThat(engine.isOn("meds.a", null)).contains(true);
                });
    }

    @Test
    @DisplayName("a server that trickles its answer hits the call's deadline: one WARN TIMEOUT, the snapshot kept")
    void tricklingServerHitsTheDeadline() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(1), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);

                    // 40 chunks over 4 s: each gap (100 ms) is under the response timeout (1 s), the whole
                    // answer is far past the deadline (connect 200 ms + response 1 s).
                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson(fixture("properties.json"))
                            .withChunkedDribbleDelay(40, 4000)));
                    FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(switchedOff("meds.a"))));
                    long start = System.nanoTime();
                    refresh(refresher);

                    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(3000));
                    assertThat(engine.property(SWITCH)).contains("refund");
                    assertThat(engine.isOn("meds.a", null)).as("the group's switch-off landed after the timeout")
                            .contains(false);
                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).endsWith("error=TIMEOUT"));
                });
    }

    @Test
    @DisplayName("an answer over 1 MB fails the fetch: one WARN BODY_TOO_LARGE, the snapshot kept")
    void oversizedBodyFailsAndKeepsSnapshot() throws Exception {
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        withRefresher(properties(null, Duration.ofSeconds(2), Duration.ofHours(1)), new FlagSnapshotUpdater(engine),
                refresher -> {
                    serveFixtures();
                    refresh(refresher);

                    FF4J.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson("[ { \"name\" : \"meds.big\", \"value\" : \""
                            + "x".repeat(FlagDocument.MAX_BODY_BYTES) + "\" } ]")));
                    FF4J.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(switchedOff("meds.a"))));
                    refresh(refresher);

                    assertThat(engine.property(SWITCH)).contains("refund");
                    assertThat(engine.property("meds.big")).isEmpty();
                    assertThat(engine.isOn("meds.a", null)).as("the group's switch-off landed despite the 1 MB answer")
                            .contains(false);
                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).endsWith("error=BODY_TOO_LARGE"));
                });
    }

    @Test
    @DisplayName("closing the context stops the refresher: no elioo-flags thread is left")
    void contextCloseLeavesNoRefresherThreads() throws Exception {
        serveFixtures();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        runner.withAllowBeanDefinitionOverriding(true)
                .withBean("flagSnapshotUpdater", FlagSnapshotUpdater.class,
                        () -> recording(new FlagEngine(Clock.systemUTC()), threads))
                .withPropertyValues("elioo.flags.enabled=true", "elioo.flags.server.base-url=" + FF4J.baseUrl(),
                        "elioo.flags.refresh-interval=50ms")
                .run(context -> await(() -> threads.size() >= 2));

        await(() -> threads.stream().noneMatch(Thread::isAlive));
        await(() -> Thread.getAllStackTraces().keySet().stream()
                .noneMatch(thread -> thread.getName().startsWith("elioo-flags")));
    }

    @Test
    @DisplayName("disabled: no refresher, no call to the server; elioo.flags.local.* is loaded once")
    void disabledLoadsLocalFlags() {
        runner.withPropertyValues("elioo.flags.enabled=false", "elioo.flags.server.base-url=" + FF4J.baseUrl(),
                "elioo.flags.local.[route.GET./api/v1/meds/patient/readings]=false",
                "elioo.flags.local." + SWITCH + "=plain")
                .run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean(ReactiveFlagRefresher.class)
                            .hasSingleBean(FeatureSwitches.class);
                    FlagEngine engine = context.getBean(FlagEngine.class);

                    assertThat(engine.isOn("route.GET./api/v1/meds/patient/readings", null)).isEqualTo(Optional.of(false));
                    assertThat(context.getBean(Client.class).getStringValue(SWITCH, "refund")).isEqualTo("plain");
                    assertThat(FF4J.getAllServeEvents()).isEmpty();
                });
    }

    @Test
    @DisplayName("enabled without elioo.flags.server.base-url refuses startup")
    void enabledWithoutBaseUrlRefusesStartup() {
        runner.withPropertyValues("elioo.flags.enabled=true")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("elioo.flags.server.base-url"));
    }
}
