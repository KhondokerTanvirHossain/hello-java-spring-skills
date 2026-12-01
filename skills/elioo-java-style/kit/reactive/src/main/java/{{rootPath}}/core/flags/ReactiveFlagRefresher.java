package {{root}}.core.flags;

import java.time.Duration;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import io.netty.channel.ChannelOption;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.util.retry.Retry;

/**
 * Fetches the service's flags from the ff4j server every {@code elioo.flags.refresh-interval} and
 * hands them to {@link FlagSnapshotUpdater} (P41, spec §5.1–§5.2). Started with the application
 * context, it fetches at once and then on every tick; a tick that comes while a fetch is still
 * running is dropped. Startup does not wait for it, so the code defaults apply until the first
 * fetch arrives.
 *
 * <ul>
 *   <li>Its own scheduler ({@value #POOL_NAME}, a bounded-elastic thread): the ticks, the parsing
 *       and the swap run there, never on an event loop, and nothing blocks. Stopped with the
 *       context.</li>
 *   <li>Its own {@link WebClient} on its own pool, {@value #POOL_NAME}: one connection, no pending
 *       slot (the two calls run one after the other), connect and response timeouts from
 *       {@code elioo.flags.server.*}. The pool is named, sized and measured
 *       ({@code reactor.netty.connection.provider.*}, tag {@code name}) on purpose (GUIDE §9 pool
 *       rule), not left at Reactor Netty's defaults, and no service call waits behind a flag poll.</li>
 *   <li>Two calls: {@link FlagDocument#PROPERTIES_PATH}, then {@link FlagDocument#GROUP_PATH} for
 *       the group named after the service. A 404 from the group is "no feature left" (ff4j's answer
 *       for an empty group); any other status but 2xx fails the fetch with its code only, the body
 *       released unread, so no body reaches an exception or a log line.</li>
 *   <li>{@code Authorization: Bearer <token>} when {@code elioo.flags.server.token} is set.</li>
 * </ul>
 */
public final class ReactiveFlagRefresher implements SmartLifecycle, DisposableBean {

    /** The pool's and the scheduler's name, as Reactor Netty's metrics and thread dumps show it. */
    public static final String POOL_NAME = "elioo-flags";

    /** 30 s: below the 60 s idle timeout of common load balancers; the default interval reuses it. */
    static final Duration MAX_IDLE_TIME = Duration.ofSeconds(30);

    /** 5 min: the connection is reopened now and then, so it follows the server's pods. */
    static final Duration MAX_LIFE_TIME = Duration.ofMinutes(5);

    /** Reactor Pool's refusal when the pool is full and has no pending slot (by simple name: shaded). */
    private static final String POOL_BUSY = "PoolAcquirePendingLimitException";
    private static final int POOL_BUSY_RETRIES = 5;
    private static final Duration POOL_BUSY_DELAY = Duration.ofMillis(20);

    private final ConnectionProvider connectionProvider;
    private final WebClient client;
    private final String service;
    private final Duration interval;
    private final FlagSnapshotUpdater updater;
    private final Scheduler scheduler;
    private Disposable ticks;

    public ReactiveFlagRefresher(FlagsProperties properties, String service, FlagSnapshotUpdater updater) {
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
                .build();
        this.service = service;
        this.interval = properties.refreshInterval();
        this.updater = updater;
        this.scheduler = Schedulers.newBoundedElastic(1, 16, POOL_NAME);
    }

    static ConnectionProvider connectionProvider(FlagsProperties.Server server) {
        return ConnectionProvider.builder(POOL_NAME)
                .maxConnections(1)
                .pendingAcquireMaxCount(0)
                .pendingAcquireTimeout(server.connectTimeout())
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

    /** One fetch; completes empty, never with an error: an error would end the ticks. */
    Mono<Void> refreshOnce() {
        return call(FlagDocument.PROPERTIES_PATH, false)
                .zipWhen(properties -> call(FlagDocument.GROUP_PATH, true))
                .publishOn(scheduler)
                .map(fetched -> FlagDocument.forService(service, fetched.getT2(), fetched.getT1()))
                .doOnNext(updater::succeeded)
                .doOnError(updater::failed)
                .onErrorComplete()
                .then();
    }

    /**
     * One call. Reactor Netty hands a connection back to the pool just after the response has
     * completed, so the next call can find the pool's one connection still on its way back and,
     * with no pending slot, be refused. The pool is this refresher's alone and its calls never
     * overlap, so that refusal only ever means "wait a moment": it is retried a few times.
     */
    private Mono<String> call(String path, boolean group) {
        return client.get().uri(path, service).exchangeToMono(response -> body(response, group))
                .retryWhen(Retry.fixedDelay(POOL_BUSY_RETRIES, POOL_BUSY_DELAY)
                        .scheduler(scheduler).filter(ReactiveFlagRefresher::poolBusy));
    }

    /** The pool's refusal of a call while its connection is in use; Reactor Netty shades the class. */
    static boolean poolBusy(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (POOL_BUSY.equals(cause.getClass().getSimpleName())) {
                return true;
            }
        }
        return false;
    }

    private static Mono<String> body(ClientResponse response, boolean group) {
        int status = response.statusCode().value();
        if (group && status == 404) {
            return response.releaseBody().thenReturn(FlagDocument.NO_FEATURES);
        }
        if (!response.statusCode().is2xxSuccessful()) {
            return response.releaseBody().then(Mono.error(FlagSnapshotUpdater.FetchFailure.status(status)));
        }
        return response.bodyToMono(String.class).defaultIfEmpty("");
    }
}
