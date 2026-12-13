package com.elioo.appointment.core.flags;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.context.SmartLifecycle;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

import io.micrometer.observation.ObservationRegistry;
import io.netty.handler.timeout.ReadTimeoutException;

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
 *   <li>Two calls, one after the other: {@link FlagDocument#SERVICE_PROPERTIES_PATH}, the service's
 *       share of the properties (F96), then {@link FlagDocument#GROUP_PATH} for the group named after
 *       the service. A 404 from the group is "no feature left" (ff4j's answer for an empty group);
 *       any other status but 2xx fails the call with its code only, so no body reaches an exception
 *       or a log line. An answer over {@link FlagDocument#MAX_BODY_BYTES} fails it too.</li>
 *   <li>A failed properties call does not stop the group's: when the group answers, its
 *       switch-offs apply with the last properties ({@link FlagSnapshotUpdater#switchOffsOnly}) and
 *       the failure is reported. A group 404 after a failed properties call is a failure, not "no
 *       feature left": a wrong base URL answers 404 to both. When the group fails too, or answers
 *       what does not parse, the properties' failure is the one reported.</li>
 *   <li>A timeout is {@code TIMEOUT}, whichever fired: the call's deadline, or the client's
 *       response timeout from {@code elioo.http-client.*}.</li>
 *   <li>{@code Authorization: Bearer <token>} when {@code elioo.flags.server.token} is set.</li>
 *   <li>No trace per poll: the client records no observations.</li>
 *   <li>After the fetch, when {@link FlagRegistrar#due()}: the service's {@link FlagRegistration}
 *       (P47, spec §5.4), {@code POST} {@link FlagRegistration#PATH} as JSON with
 *       {@code Authorization: Bearer <register token>} in place of the read token, within the same
 *       call deadline. A 2xx is a success; any other status, a timeout or no server fails it with
 *       its code only, and the next refresh tries again. It runs after the fetch has replaced the
 *       snapshot, in its own try, so it never delays or fails the fetch.</li>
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
    private final FlagRegistrar registrar;
    private ScheduledExecutorService scheduler;

    /** A refresher that never registers ({@link FlagRegistrar#off()}). */
    public ServletFlagRefresher(RestClient.Builder restClientBuilder, FlagsProperties properties, String service,
                                FlagSnapshotUpdater updater) {
        this(restClientBuilder, properties, service, updater, FlagRegistrar.off());
    }

    public ServletFlagRefresher(RestClient.Builder restClientBuilder, FlagsProperties properties, String service,
                                FlagSnapshotUpdater updater, FlagRegistrar registrar) {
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
        this.registrar = registrar;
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
     * One fetch, then the registration when it is due. Never throws, not even an {@link Error}:
     * anything thrown would end the schedule without a word, and the service would keep its last
     * flags for good. Every failure is reported instead, and the next interval tries again.
     */
    void refreshOnce() {
        try {
            String properties = null;
            Exception propertiesError = null;
            try {
                properties = call(FlagDocument.SERVICE_PROPERTIES_PATH, false);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                propertiesError = e;
            }
            String group;
            try {
                group = call(FlagDocument.GROUP_PATH, true);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                if (propertiesError == null) {
                    throw e;
                }
                group = null; // both failed: the properties' failure is the one reported
            }
            if (propertiesError == null) {
                updater.groupFound(service, group != null);
                updater.succeeded(FlagDocument.forService(service, group == null ? FlagDocument.NO_FEATURES : group,
                        properties));
            } else {
                propertiesFailed(group, propertiesError);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (Throwable e) {
            updater.failed(e);
        }
        register();
    }

    /**
     * The properties call failed: the group's switch-offs apply when it answered features that parse;
     * otherwise (its 404, its failure, a body that does not parse) the properties' failure is reported.
     */
    private void propertiesFailed(String group, Exception propertiesError) {
        FlagDocument fetched = null;
        if (group != null) {
            try {
                fetched = FlagDocument.forService(service, group, FlagDocument.NO_PROPERTIES);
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

    /** Sends the registration when it is due; a failure is the registrar's to report, never the fetch's. */
    private void register() {
        try {
            if (!registrar.due()) {
                return;
            }
            byte[] document = registrar.registration().toJson().getBytes(StandardCharsets.UTF_8);
            String token = registrar.token();
            withinDeadline(() -> client.post().uri(FlagRegistration.PATH)
                    .headers(headers -> headers.setBearerAuth(token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(document)
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw FlagSnapshotUpdater.FetchFailure.status(response.getStatusCode().value());
                        }
                        return null;
                    }));
            registrar.succeeded();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            registrar.failed(e);
        }
    }

    /** The body of one call; {@code null} for the group's 404. */
    private String call(String path, boolean group) throws Exception {
        return withinDeadline(() -> client.get().uri(path, service)
                .exchange((request, response) -> body(response, group)));
    }

    /**
     * Runs one call on its own virtual thread and waits at most the call deadline; past it the call
     * is interrupted, which cancels the request, and fails with {@code TIMEOUT}.
     */
    private <T> T withinDeadline(Callable<T> work) throws Exception {
        FutureTask<T> call = new FutureTask<>(work);
        Thread.ofVirtual().name(CALL_THREAD_NAME).start(call);
        try {
            return call.get(callDeadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (timedOut(e.getCause())) {
                throw new FlagSnapshotUpdater.FetchFailure(FlagSnapshotUpdater.FetchFailure.TIMEOUT);
            }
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

    /**
     * The client's own timeout, wherever it sits in the cause chain: Reactor Netty's response timeout
     * (the kit's request factory), or a socket's or the JDK client's for a builder given another one.
     */
    static boolean timedOut(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof ReadTimeoutException || cause instanceof SocketTimeoutException
                    || cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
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
