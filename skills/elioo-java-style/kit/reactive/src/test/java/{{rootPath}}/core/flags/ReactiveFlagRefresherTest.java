package {{root}}.core.flags;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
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

import {{root}}.core.config.ClockConfig;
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

/**
 * The reactive refresher (P41, spec §5.1–§5.2) against WireMock serving ff4j-webapi 3.0.0's own
 * JSON ({@code src/test/resources/flags/}) under the service's group: a fetch replaces the snapshot,
 * even when empty; a failure keeps it with one WARN and one INFO on recovery; it runs on its own
 * scheduler, never an event loop, over its own pool of one connection; disabled, only
 * {@code elioo.flags.local.*} apply.
 */
@DisplayName("Reactive flag refresher")
class ReactiveFlagRefresherTest {

    private static final String SERVICE = "meds";
    private static final String GROUP = "/ff4j/store/groups/meds";
    private static final String PROPERTIES = "/ff4j/propertyStore/properties";
    private static final String SWITCH = "meds.appointment.cancellation";
    private static final Duration WAIT = Duration.ofSeconds(5);

    /** Stands for whatever an error or malformed body may carry; it must never reach a log line. */
    private static final String BODY_MARKER = "body-marker-patient-diagnosis";

    private static final WireMockServer FF4J = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ClockConfig.class, FeatureFlagsConfig.class)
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

                    assertThat(engine.isOn("meds.a", null)).isEmpty();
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
                            "{\"uid\":\"meds.dark\",\"enable\":true"),
                            fixture("properties.json").replace("\"value\" : \"refund\"", "\"value\" : \"plain\""));
                    refresh(refresher);
                    refresh(refresher);

                    assertThat(engine.property(SWITCH)).contains("plain");
                    assertThat(engine.isOn("meds.dark", null)).contains(true);
                    assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage).containsExactlyInAnyOrder(
                            "Flag changed: flag=" + SWITCH + ", refund -> plain",
                            "Flag changed: flag=meds.dark, off -> on");
                });
    }

    @Test
    @DisplayName("with a token, both calls carry Authorization: Bearer <token>")
    void tokenSentAsBearer() throws Exception {
        serveFixtures();
        withRefresher(properties("s3cret", Duration.ofSeconds(1), Duration.ofHours(1)),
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
    @DisplayName("its own pool is named elioo-flags, with one connection and no pending slot")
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
                        assertThat(pending.value()).isEqualTo(0.0);
                    });
        } finally {
            Metrics.removeRegistry(registry);
        }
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
