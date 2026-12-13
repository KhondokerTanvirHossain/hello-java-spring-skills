package com.elioo.appointment.core.flags;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.config.HttpClientConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.json.JsonMapper;

/**
 * The servlet refresher registers the service's routes and switches with the flags server (P47,
 * spec §5.4), against WireMock: after the refresh's fetch, on the refresher's thread, with the
 * register token; once per interval, retried on the next refresh after a failure with one WARN of
 * the status only; never delaying the fetch, never holding up startup.
 */
@DisplayName("Servlet flag registration")
class ServletFlagRegistrationTest {

    private static final String SERVICE = "meds";
    private static final String GROUP = "/ff4j/store/groups/meds";
    private static final String PROPERTIES = "/ff4j/propertyStore/properties?service=meds";
    private static final String READ_TOKEN = "read-s3cret";
    private static final String REGISTER_TOKEN = "register-s3cret";
    private static final Duration INTERVAL = Duration.ofHours(24);

    /** Stands for whatever an error body may carry; it must never reach a log line. */
    private static final String BODY_MARKER = "body-marker-patient-diagnosis";

    private static final FlagRegistration DOCUMENT = new FlagRegistration(SERVICE,
            List.of(new FlagRegistration.Route("route.GET./api/v1/meds/patient/a", true),
                    new FlagRegistration.Route("route.POST./api/v1/meds/patient/b/{id}", false)),
            List.of(new FlagRegistration.Switch("meds.appointment.cancellation", List.of("plain", "refund"), "refund")));

    private static final WireMockServer SERVER =
            new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

    private final ApplicationContextRunner http = new ApplicationContextRunner()
            .withUserConfiguration(HttpClientConfig.class)
            .withPropertyValues(
                    "elioo.http-client.max-connections=5",
                    "elioo.http-client.pending-acquire-max-count=10",
                    "elioo.http-client.connect-timeout=2s",
                    "elioo.http-client.response-timeout=5s");

    private final MutableClock clock = new MutableClock();
    private final Logger registrarLog = (Logger) LoggerFactory.getLogger(FlagRegistrar.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    /** A clock the test moves. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-04T10:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @BeforeAll
    static void start() {
        SERVER.start();
    }

    @AfterAll
    static void stop() {
        SERVER.stop();
    }

    @BeforeEach
    void reset() {
        SERVER.resetAll();
        logged.start();
        registrarLog.addAppender(logged);
    }

    @AfterEach
    void detach() {
        registrarLog.detachAppender(logged);
    }

    private static String fixture(String name) {
        try (InputStream in = ServletFlagRegistrationTest.class.getResourceAsStream("/flags/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void serveFixtures() {
        SERVER.stubFor(get(urlEqualTo(GROUP)).willReturn(okJson(fixture("features-group.json"))));
        SERVER.stubFor(get(urlEqualTo(PROPERTIES)).willReturn(okJson(fixture("properties.json"))));
    }

    private static void acceptRegistrations() {
        SERVER.stubFor(post(urlEqualTo(FlagRegistration.PATH))
                .willReturn(okJson("{\"created\":3,\"released\":0,\"unchanged\":0}")));
    }

    private static FlagsProperties properties(String registerToken) {
        return new FlagsProperties(true, new FlagsProperties.Server(SERVER.baseUrl(), READ_TOKEN,
                Duration.ofMillis(200), Duration.ofSeconds(1), registerToken), Duration.ofHours(1), INTERVAL, Map.of());
    }

    private FlagRegistrar registrar(String registerToken) {
        return new FlagRegistrar(() -> DOCUMENT, registerToken, INTERVAL, clock);
    }

    /** A refresher that is not started: the test drives each refresh with {@code refreshOnce()}. */
    private void withRefresher(FlagSnapshotUpdater updater, FlagRegistrar registrar, RefresherTest test) {
        http.run(context -> test.run(new ServletFlagRefresher(context.getBean(RestClient.Builder.class),
                properties(registrar.token()), SERVICE, updater, registrar)));
    }

    private interface RefresherTest {
        void run(ServletFlagRefresher refresher) throws Exception;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition met within 5 s").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static int registrations() {
        return SERVER.findAll(postRequestedFor(urlEqualTo(FlagRegistration.PATH))).size();
    }

    private List<ILoggingEvent> events(Level level) {
        return logged.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    @Test
    @DisplayName("after the first fetch, the document is POSTed as JSON with the register token; the GETs keep the read token")
    void registersAfterTheFirstFetch() {
        serveFixtures();
        acceptRegistrations();
        withRefresher(new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), registrar(REGISTER_TOKEN),
                refresher -> {
                    refresher.refreshOnce();

                    SERVER.verify(1, postRequestedFor(urlEqualTo(FlagRegistration.PATH))
                            .withHeader("Authorization", equalTo("Bearer " + REGISTER_TOKEN))
                            .withHeader("Content-Type", equalTo("application/json"))
                            .withRequestBody(equalToJson(DOCUMENT.toJson())));
                    SERVER.verify(getRequestedFor(urlEqualTo(GROUP))
                            .withHeader("Authorization", equalTo("Bearer " + READ_TOKEN)));
                    SERVER.verify(getRequestedFor(urlEqualTo(PROPERTIES))
                            .withHeader("Authorization", equalTo("Bearer " + READ_TOKEN)));
                    List<String> received = new ArrayList<>(SERVER.getAllServeEvents().stream()
                            .map(event -> event.getRequest().getMethod() + " " + event.getRequest().getUrl()).toList());
                    Collections.reverse(received);
                    assertThat(received).as("the registration follows the fetch (the journal lists newest first)")
                            .containsExactly("GET " + PROPERTIES, "GET " + GROUP, "POST " + FlagRegistration.PATH);
                    assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                            .containsExactly("Flags registered: routes=2, switches=1");
                });
    }

    @Test
    @DisplayName("without a register token nothing is sent, and one INFO line says so")
    void noRegisterTokenSendsNothingAndLogsOneInfo() {
        serveFixtures();
        acceptRegistrations();
        withRefresher(new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), registrar(null), refresher -> {
            refresher.refreshOnce();
            refresher.refreshOnce();

            assertThat(registrations()).isZero();
            assertThat(SERVER.findAll(getRequestedFor(urlEqualTo(GROUP)))).hasSize(2);
            assertThat(events(Level.INFO)).extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactly("Flag registration off: no elioo.flags.server.register-token");
            assertThat(events(Level.WARN)).isEmpty();
        });
    }

    @Test
    @DisplayName("a failed registration (500) is retried on the next refresh: two POSTs, one WARN HTTP_500, no body logged")
    void failedRegistrationIsRetriedOnTheNextRefresh() {
        serveFixtures();
        SERVER.stubFor(post(urlEqualTo(FlagRegistration.PATH)).inScenario("registration")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(500).withHeader("Content-Type", "text/plain").withBody(BODY_MARKER))
                .willSetStateTo("recovered"));
        SERVER.stubFor(post(urlEqualTo(FlagRegistration.PATH)).inScenario("registration")
                .whenScenarioStateIs("recovered")
                .willReturn(ok()));
        withRefresher(new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), registrar(REGISTER_TOKEN),
                refresher -> {
                    refresher.refreshOnce();
                    refresher.refreshOnce();
                    refresher.refreshOnce();

                    assertThat(registrations()).as("a failure, its retry, then nothing until the interval").isEqualTo(2);
                    assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                            assertThat(warn.getFormattedMessage()).endsWith("error=HTTP_500"));
                    assertThat(logged.list).allSatisfy(event -> {
                        assertThat(event.getThrowableProxy()).as("no stack trace, no exception message").isNull();
                        assertThat(event.getFormattedMessage()).doesNotContain(BODY_MARKER)
                                .doesNotContain(REGISTER_TOKEN).doesNotContain(FlagRegistration.PATH);
                    });
                });
    }

    @Test
    @DisplayName("refreshes inside the interval send one POST; once the interval has passed, the next refresh sends another")
    void registersAgainOnlyAfterTheInterval() {
        serveFixtures();
        acceptRegistrations();
        withRefresher(new FlagSnapshotUpdater(new FlagEngine(Clock.systemUTC())), registrar(REGISTER_TOKEN),
                refresher -> {
                    refresher.refreshOnce();
                    clock.advance(Duration.ofHours(1));
                    refresher.refreshOnce();
                    clock.advance(Duration.ofHours(22));
                    refresher.refreshOnce();
                    assertThat(registrations()).isEqualTo(1);

                    clock.advance(INTERVAL);
                    refresher.refreshOnce();
                    assertThat(registrations()).isEqualTo(2);
                });
    }

    @Test
    @DisplayName("a POST that stalls past the deadline never delays the fetch: the snapshot is replaced first; one WARN TIMEOUT")
    void registrationNeverDelaysTheFetch() {
        serveFixtures();
        SERVER.stubFor(post(urlEqualTo(FlagRegistration.PATH)).willReturn(ok().withFixedDelay(5000)));
        FlagEngine engine = new FlagEngine(Clock.systemUTC());
        AtomicReference<Optional<Boolean>> seenBeforeThePost = new AtomicReference<>();
        FlagRegistrar registrar = new FlagRegistrar(() -> {
            seenBeforeThePost.compareAndSet(null, engine.isOn("meds.a", null));
            return DOCUMENT;
        }, REGISTER_TOKEN, INTERVAL, clock);
        withRefresher(new FlagSnapshotUpdater(engine), registrar, refresher -> {
            long start = System.nanoTime();
            refresher.refreshOnce();

            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("the POST gives up at its deadline (1.2 s)")
                    .isLessThan(Duration.ofMillis(3000));
            assertThat(seenBeforeThePost.get()).as("the snapshot when the POST started").contains(true);
            assertThat(registrations()).isEqualTo(1);
            assertThat(events(Level.WARN)).singleElement().satisfies(warn ->
                    assertThat(warn.getFormattedMessage()).endsWith("error=TIMEOUT"));
        });
    }

    @Test
    @DisplayName("the context starts while the flags server is down; the registration fails with one WARN, after startup")
    void contextStartsWhileTheServerIsDown() throws Exception {
        // Bound, never listening: a connection to the port is refused, and no listener can take it during the test.
        try (Socket held = new Socket()) {
            held.bind(new InetSocketAddress("127.0.0.1", 0));
            String down = "http://127.0.0.1:" + held.getLocalPort();
            http.withUserConfiguration(ClockConfig.class, FeatureFlagsConfig.class)
                    .withBean(SecurityErrorWriter.class, () -> new SecurityErrorWriter(Clock.systemUTC(),
                            JsonMapper.builder().build(), "https://example.org/errors/"))
                    .withPropertyValues("spring.application.name=" + SERVICE, "elioo.flags.enabled=true",
                            "elioo.flags.server.base-url=" + down,
                            "elioo.flags.server.register-token=" + REGISTER_TOKEN,
                            "elioo.flags.refresh-interval=1h", "elioo.flags.registration-interval=24h",
                            "elioo.flags.server.connect-timeout=200ms", "elioo.flags.server.response-timeout=1s")
                    .run(context -> {
                        assertThat(context).hasNotFailed().hasSingleBean(FlagRegistrar.class)
                                .hasSingleBean(ServletFlagRefresher.class);
                        await(() -> !events(Level.WARN).isEmpty());

                        assertThat(events(Level.WARN)).singleElement().satisfies(warn -> {
                            assertThat(warn.getThreadName()).isEqualTo(ServletFlagRefresher.THREAD_NAME);
                            assertThat(warn.getFormattedMessage()).startsWith("Flag registration failing")
                                    .doesNotContain(down).doesNotContain(REGISTER_TOKEN);
                        });
                    });
        }
    }

    /** The service's one route, for the registration the configuration builds. */
    @RestController
    static class Readings {

        @GetMapping("/api/v1/meds/patient/readings")
        String readings() {
            return "readings";
        }
    }

    /** The service's one switch. */
    @Configuration(proxyBeanMethods = false)
    static class MedsSwitches {

        public interface Cancellation {
            String cancel();
        }

        @Bean
        Cancellation cancellation(FeatureSwitches switches) {
            return switches.choose("appointment.cancellation", Cancellation.class,
                    Map.of("plain", () -> "plain", "refund", () -> "refund"), "refund");
        }
    }

    @Test
    @DisplayName("enabled with a register token, the service registers its controller routes and its switches")
    void theContextRegistersItsRoutesAndSwitches() {
        serveFixtures();
        acceptRegistrations();
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class))
                .withUserConfiguration(HttpClientConfig.class, ClockConfig.class, FeatureFlagsConfig.class,
                        Readings.class, MedsSwitches.class)
                .withBean(SecurityErrorWriter.class, () -> new SecurityErrorWriter(Clock.systemUTC(),
                        JsonMapper.builder().build(), "https://example.org/errors/"))
                .withPropertyValues("spring.application.name=" + SERVICE, "elioo.flags.enabled=true",
                        "elioo.flags.server.base-url=" + SERVER.baseUrl(),
                        "elioo.flags.server.register-token=" + REGISTER_TOKEN, "elioo.flags.refresh-interval=1h",
                        "elioo.flags.server.connect-timeout=200ms", "elioo.flags.server.response-timeout=1s",
                        "elioo.http-client.max-connections=5", "elioo.http-client.pending-acquire-max-count=10",
                        "elioo.http-client.connect-timeout=2s", "elioo.http-client.response-timeout=5s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    await(() -> registrations() == 1);

                    SERVER.verify(postRequestedFor(urlEqualTo(FlagRegistration.PATH)).withRequestBody(equalToJson("""
                            {"service":"meds",
                             "routes":[{"flag":"route.GET./api/v1/meds/patient/readings","released":true}],
                             "switches":[{"name":"meds.appointment.cancellation","variants":["plain","refund"],
                                          "default":"refund"}]}
                            """)));
                });
    }

    @Test
    @DisplayName("disabled: no registrar, nothing registers")
    void disabledRegistersNothing() {
        http.withUserConfiguration(ClockConfig.class, FeatureFlagsConfig.class)
                .withBean(SecurityErrorWriter.class, () -> new SecurityErrorWriter(Clock.systemUTC(),
                        JsonMapper.builder().build(), "https://example.org/errors/"))
                .withPropertyValues("spring.application.name=" + SERVICE, "elioo.flags.enabled=false",
                        "elioo.flags.server.base-url=" + SERVER.baseUrl(),
                        "elioo.flags.server.register-token=" + REGISTER_TOKEN, "elioo.flags.refresh-interval=1h",
                        "elioo.flags.server.connect-timeout=200ms", "elioo.flags.server.response-timeout=1s")
                .run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean(FlagRegistrar.class)
                            .doesNotHaveBean(ServletFlagRefresher.class);
                    assertThat(SERVER.getAllServeEvents()).isEmpty();
                    assertThat(logged.list).isEmpty();
                });
    }
}
