package {{root}}.core.flags;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.context.SmartLifecycle;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

import io.micrometer.observation.ObservationRegistry;

/**
 * Fetches the service's flags from the ff4j server every {@code elioo.flags.refresh-interval} and
 * hands them to {@link FlagSnapshotUpdater} (P41, spec §5.1–§5.2). Started with the application
 * context, it fetches at once and then once per interval after the last fetch ended; startup does
 * not wait for it, so the code defaults apply until the first fetch arrives.
 *
 * <ul>
 *   <li>Its own thread: one virtual-thread scheduled executor ({@value #THREAD_NAME}), never a
 *       request thread; stopped with the context.</li>
 *   <li>The kit's {@link RestClient.Builder} (GUIDE §9): the sized pool of
 *       {@code elioo.http-client.*}. Each call also has its own deadline,
 *       {@code elioo.flags.server.connect-timeout} plus {@code response-timeout}; past it the call is
 *       interrupted, which cancels the request.</li>
 *   <li>Two calls, one after the other: {@link FlagDocument#PROPERTIES_PATH}, then
 *       {@link FlagDocument#GROUP_PATH} for the group named after the service. A 404 from the group is
 *       "no feature left" (ff4j's answer for an empty group); any other status but 2xx fails the
 *       fetch with its code only, so no body reaches an exception or a log line. An answer over
 *       {@link FlagDocument#MAX_BODY_BYTES} fails it too.</li>
 *   <li>{@code Authorization: Bearer <token>} when {@code elioo.flags.server.token} is set.</li>
 *   <li>No trace per poll: the client records no observations.</li>
 * </ul>
 */
public final class ServletFlagRefresher implements SmartLifecycle {

    /** The refresher's thread, as thread dumps and logs show it. */
    public static final String THREAD_NAME = "elioo-flags-refresh";

    /** The thread of one call, interrupted when the call outlives its deadline. */
    static final String CALL_THREAD_NAME = "elioo-flags-call";

    private final RestClient client;
    private final String service;
    private final Duration interval;
    private final Duration callDeadline;
    private final FlagSnapshotUpdater updater;
    private ScheduledExecutorService scheduler;

    public ServletFlagRefresher(RestClient.Builder restClientBuilder, FlagsProperties properties, String service,
                                FlagSnapshotUpdater updater) {
        FlagsProperties.Server server = properties.server();
        this.client = restClientBuilder
                .baseUrl(server.baseUrl())
                .defaultHeaders(headers -> {
                    if (server.token() != null) {
                        headers.setBearerAuth(server.token());
                    }
                })
                .observationRegistry(ObservationRegistry.NOOP)
                .build();
        this.service = service;
        this.interval = properties.refreshInterval();
        this.callDeadline = server.connectTimeout().plus(server.responseTimeout());
        this.updater = updater;
    }

    @Override
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name(THREAD_NAME).factory());
        scheduler.scheduleWithFixedDelay(this::refreshOnce, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Interrupts a running fetch and waits for the refresher's thread to end, at most one call deadline. */
    @Override
    public synchronized void stop() {
        if (scheduler == null) {
            return;
        }
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(callDeadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        scheduler = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }

    /**
     * One fetch. Never throws, not even an {@link Error}: anything thrown would end the schedule
     * without a word, and the service would keep its last flags for good. Every failure is reported
     * instead, and the next interval tries again.
     */
    void refreshOnce() {
        try {
            String properties = call(FlagDocument.PROPERTIES_PATH, false);
            String group = call(FlagDocument.GROUP_PATH, true);
            updater.groupFound(service, group != null);
            updater.succeeded(FlagDocument.forService(service, group == null ? FlagDocument.NO_FEATURES : group,
                    properties));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            updater.failed(e);
        }
    }

    /** The body of one call; {@code null} for the group's 404 (no feature left). */
    private String call(String path, boolean group) throws Exception {
        FutureTask<String> call = new FutureTask<>(() -> client.get().uri(path, service)
                .exchange((request, response) -> body(response, group)));
        Thread.ofVirtual().name(CALL_THREAD_NAME).start(call);
        try {
            return call.get(callDeadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        } catch (TimeoutException e) {
            throw new FlagSnapshotUpdater.FetchFailure(FlagSnapshotUpdater.FetchFailure.TIMEOUT);
        } finally {
            call.cancel(true);
        }
    }

    private static String body(ClientHttpResponse response, boolean group) throws IOException {
        int status = response.getStatusCode().value();
        if (group && status == 404) {
            return null;
        }
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw FlagSnapshotUpdater.FetchFailure.status(status);
        }
        byte[] body = response.getBody().readNBytes(FlagDocument.MAX_BODY_BYTES + 1);
        if (body.length > FlagDocument.MAX_BODY_BYTES) {
            throw new FlagSnapshotUpdater.FetchFailure(FlagSnapshotUpdater.FetchFailure.BODY_TOO_LARGE);
        }
        return new String(body, StandardCharsets.UTF_8);
    }
}
