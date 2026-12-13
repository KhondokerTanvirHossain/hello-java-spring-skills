package com.elioo.appointment.core.flags;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.TimeoutException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * Fetches the service's flags from the ff4j server every {@code elioo.flags.refresh-interval} and
 * hands them to {@link FlagSnapshotUpdater} (P41, spec §5.1–§5.2). Started with the application
 * context, it fetches at once and then on every tick; a tick that comes while a fetch is still
 * running is dropped. Startup does not wait for it, so the code defaults apply until the first
 * fetch arrives.
 *
 * <ul>
 *   <li>Its own scheduler ({@value #POOL_NAME}, one bounded-elastic daemon thread): the ticks, the
 *       parsing and the swap run there, never on an event loop, and nothing blocks. Stopped with
 *       the context; a daemon thread never holds the JVM open.</li>
 *   <li>Its own {@link WebClient} on its own pool, {@value #POOL_NAME}: one connection and one
 *       pending slot, connect and response timeouts from {@code elioo.flags.server.*}. The two calls
 *       run one after the other, but Reactor Netty hands a connection back to the pool just after
 *       the response completes, or closes it after a call that was cut off, so the next call may
 *       wait that moment in the pending slot, up to a call deadline; nothing else ever waits
 *       there. The pool is named, sized and measured
 *       ({@code reactor.netty.connection.provider.*}, tag {@code name}) on purpose (GUIDE §9 pool
 *       rule), not left at Reactor Netty's defaults, and no service call shares it.</li>
 *   <li>Each call also has a deadline, {@code connect-timeout} plus {@code response-timeout}, as on
 *       the servlet stack: a server that trickles its answer cannot stall refreshing.</li>
 *   <li>Two calls: {@link FlagDocument#SERVICE_PROPERTIES_PATH}, the service's share of the
 *       properties (F96), then {@link FlagDocument#GROUP_PATH} for the group named after the
 *       service. A 404 from the group is "no feature left" (ff4j's answer for an empty group); any
 *       other status but 2xx fails the call with its code only, the body released unread, so no
 *       body reaches an exception or a log line. An answer over {@link FlagDocument#MAX_BODY_BYTES}
 *       fails it too.</li>
 *   <li>A failed properties call does not stop the group's: when the group answers, its
 *       switch-offs apply with the last properties ({@link FlagSnapshotUpdater#switchOffsOnly}) and
 *       the failure is reported. A group 404 after a failed properties call is a failure, not "no
 *       feature left": a wrong base URL answers 404 to both. When the group fails too, or answers
 *       what does not parse, the properties' failure is the one reported.</li>
 *   <li>A timeout is {@code TIMEOUT}, whichever fired: the call's deadline or the response
 *       timeout.</li>
 *   <li>{@code Authorization: Bearer <token>} when {@code elioo.flags.server.token} is set.</li>
 *   <li>After the fetch, when {@link FlagRegistrar#due()}: the service's {@link FlagRegistration}
 *       (P47, spec §5.4), {@code POST} {@link FlagRegistration#PATH} as JSON with
 *       {@code Authorization: Bearer <register token>} in place of the read token, on the same
 *       client and scheduler, within the same call deadline. A 2xx is a success; any other status,
 *       a timeout or no server fails it with its code only, and the next refresh tries again. It
 *       starts after the fetch has replaced the snapshot (or failed), with its own error handling,
 *       so it never delays or fails the fetch.</li>
 * </ul>
 */
public final class ReactiveFlagRefresher implements SmartLifecycle, DisposableBean {

    /** The pool's and the scheduler's name, as Reactor Netty's metrics and thread dumps show it. */
    public static final String POOL_NAME = "elioo-flags";

    /** 30 s: below the 60 s idle timeout of common load balancers; the default interval reuses it. */
    static final Duration MAX_IDLE_TIME = Duration.ofSeconds(30);

    /** 5 min: the connection is reopened now and then, so it follows the server's pods. */
    static final Duration MAX_LIFE_TIME = Duration.ofMinutes(5);

    private final ConnectionProvider connectionProvider;
    private final WebClient client;
    private final String service;
    private final Duration interval;
    private final Duration callDeadline;
    private final FlagSnapshotUpdater updater;
    private final FlagRegistrar registrar;
    private final Scheduler scheduler;
    private Disposable ticks;

    /** A refresher that never registers ({@link FlagRegistrar#off()}). */
    public ReactiveFlagRefresher(FlagsProperties properties, String service, FlagSnapshotUpdater updater) {
        this(properties, service, updater, FlagRegistrar.off());
    }

    public ReactiveFlagRefresher(FlagsProperties properties, String service, FlagSnapshotUpdater updater,
                                 FlagRegistrar registrar) {
        FlagsProperties.Server server = properties.server();
        this.connectionProvider = connectionProvider(server);
        this.client = WebClient.builder()
                .baseUrl(server.baseUrl())
                .defaultHeaders(headers -> {
                    if (server.token() != null) {
                        headers.setBearerAuth(server.token());
                    }
                })
                .clientConnector(new ReactorClientHttpConnector(httpClient(connectionProvider, server)))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(FlagDocument.MAX_BODY_BYTES))
                .build();
        this.service = service;
        this.interval = properties.refreshInterval();
        this.callDeadline = server.connectTimeout().plus(server.responseTimeout());
        this.updater = updater;
        this.registrar = registrar;
        this.scheduler = Schedulers.newBoundedElastic(1, 16, POOL_NAME, 60, true);
    }

    static ConnectionProvider connectionProvider(FlagsProperties.Server server) {
        return ConnectionProvider.builder(POOL_NAME)
                .maxConnections(1)
                .pendingAcquireMaxCount(1)
                // A call deadline, not the connect timeout: after a call cut off at its deadline (a
                // slow properties answer), the group's call waits here while the cut-off connection
                // closes, and a failed wait would also lose the group's switch-offs. The call's own
                // deadline still bounds the whole call.
                .pendingAcquireTimeout(server.connectTimeout().plus(server.responseTimeout()))
                .maxIdleTime(MAX_IDLE_TIME)
                .maxLifeTime(MAX_LIFE_TIME)
                .evictInBackground(MAX_IDLE_TIME)
                .metrics(true)
                .build();
    }

    static HttpClient httpClient(ConnectionProvider connectionProvider, FlagsProperties.Server server) {
        return HttpClient.create(connectionProvider)
                .proxyWithSystemProperties()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(server.connectTimeout().toMillis()))
                .responseTimeout(server.responseTimeout());
    }

    /** The pool, for its tests. */
    ConnectionProvider connectionProvider() {
        return connectionProvider;
    }

    @Override
    public synchronized void start() {
        if (ticks != null) {
            return;
        }
        ticks = Flux.interval(Duration.ZERO, interval, scheduler)
                .onBackpressureDrop()
                .concatMap(tick -> refreshOnce(), 0)
                .subscribe();
    }

    @Override
    public synchronized void stop() {
        if (ticks == null) {
            return;
        }
        ticks.dispose();
        ticks = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return ticks != null;
    }

    @Override
    public void destroy() {
        stop();
        scheduler.dispose();
        connectionProvider.dispose();
    }

    /**
     * One fetch, then the registration when it is due; completes empty, never with an error: an
     * error would end the ticks.
     */
    Mono<Void> refreshOnce() {
        return fetch().then(registerIfDue());
    }

    /**
     * The fetch; a failure is the updater's to report. A failed properties call is kept as its
     * error, so the group is still asked.
     */
    private Mono<Void> fetch() {
        return call(FlagDocument.SERVICE_PROPERTIES_PATH, false)
                .map(PropertiesAnswer::body)
                .onErrorResume(error -> Mono.just(PropertiesAnswer.failed(error)))
                .zipWhen(properties -> call(FlagDocument.GROUP_PATH, true).map(Optional::of)
                        // Both failed: the properties' failure is the one reported.
                        .onErrorResume(error -> properties.error() != null, error -> Mono.empty())
                        .defaultIfEmpty(Optional.empty()))
                .publishOn(scheduler)
                .doOnNext(fetched -> apply(fetched.getT1(), fetched.getT2()))
                .doOnError(updater::failed)
                .onErrorComplete()
                .then();
    }

    /** Hands one fetch to the updater. */
    private void apply(PropertiesAnswer properties, Optional<String> group) {
        if (properties.error() == null) {
            updater.groupFound(service, group.isPresent());
            updater.succeeded(FlagDocument.forService(service, group.orElse(FlagDocument.NO_FEATURES),
                    properties.json()));
        } else {
            propertiesFailed(group, properties.error());
        }
    }

    /**
     * The properties call failed: the group's switch-offs apply when it answered features that parse;
     * otherwise (its 404, its failure, a body that does not parse) the properties' failure is reported.
     */
    private void propertiesFailed(Optional<String> group, Throwable propertiesError) {
        FlagDocument fetched = null;
        if (group.isPresent()) {
            try {
                fetched = FlagDocument.forService(service, group.get(), FlagDocument.NO_PROPERTIES);
            } catch (RuntimeException e) {
                fetched = null;
            }
        }
        if (fetched == null) {
            updater.failed(propertiesError);
            return;
        }
        updater.groupFound(service, true);
        updater.switchOffsOnly(fetched, propertiesError);
    }

    /** The properties call's answer: its body, or the error it failed with. */
    private record PropertiesAnswer(String json, Throwable error) {

        static PropertiesAnswer body(String json) {
            return new PropertiesAnswer(json, null);
        }

        static PropertiesAnswer failed(Throwable error) {
            return new PropertiesAnswer(null, error);
        }
    }

    /**
     * Sends the registration when it is due; a failure is the registrar's to report, never the
     * fetch's. Decided, sent and reported on the refresher's scheduler, never an event loop.
     */
    private Mono<Void> registerIfDue() {
        return Mono.defer(() -> {
            if (!registrar.due()) {
                return Mono.<Void>empty();
            }
            byte[] document = registrar.registration().toJson().getBytes(StandardCharsets.UTF_8);
            String token = registrar.token();
            return client.post().uri(FlagRegistration.PATH)
                    .headers(headers -> headers.setBearerAuth(token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(document)
                    .exchangeToMono(response -> response.statusCode().is2xxSuccessful() ? response.releaseBody()
                            : response.releaseBody().then(Mono.<Void>error(
                                    FlagSnapshotUpdater.FetchFailure.status(response.statusCode().value()))))
                    .onErrorMap(ReactiveFlagRefresher::timedOut,
                            e -> new FlagSnapshotUpdater.FetchFailure(FlagSnapshotUpdater.FetchFailure.TIMEOUT))
                    .timeout(callDeadline, Mono.error(() -> new FlagSnapshotUpdater.FetchFailure(
                            FlagSnapshotUpdater.FetchFailure.TIMEOUT)), scheduler)
                    .publishOn(scheduler)
                    .doOnSuccess(done -> registrar.succeeded());
        }).subscribeOn(scheduler)
                .doOnError(registrar::failed)
                .onErrorComplete();
    }

    /** The body of one call, within its deadline; empty for the group's 404. */
    private Mono<String> call(String path, boolean group) {
        return client.get().uri(path, service).exchangeToMono(response -> body(response, group))
                .onErrorMap(ReactiveFlagRefresher::overCap,
                        e -> new FlagSnapshotUpdater.FetchFailure(FlagSnapshotUpdater.FetchFailure.BODY_TOO_LARGE))
                .onErrorMap(ReactiveFlagRefresher::timedOut,
                        e -> new FlagSnapshotUpdater.FetchFailure(FlagSnapshotUpdater.FetchFailure.TIMEOUT))
                .timeout(callDeadline, Mono.error(() -> new FlagSnapshotUpdater.FetchFailure(
                        FlagSnapshotUpdater.FetchFailure.TIMEOUT)), scheduler);
    }

    /** WebClient's refusal of a body over its in-memory limit, wherever it sits in the cause chain. */
    static boolean overCap(Throwable error) {
        return causedBy(error, DataBufferLimitException.class);
    }

    /** The client's response timeout, wherever it sits in the cause chain: the call's deadline in all but name. */
    static boolean timedOut(Throwable error) {
        return causedBy(error, TimeoutException.class);
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        for (Throwable cause = error; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static Mono<String> body(ClientResponse response, boolean group) {
        int status = response.statusCode().value();
        if (group && status == 404) {
            return response.releaseBody().then(Mono.empty());
        }
        if (!response.statusCode().is2xxSuccessful()) {
            return response.releaseBody().then(Mono.error(FlagSnapshotUpdater.FetchFailure.status(status)));
        }
        return response.bodyToMono(String.class).defaultIfEmpty("");
    }
}
