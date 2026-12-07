package com.elioo.appointment.core.flags;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

import lombok.extern.slf4j.Slf4j;

/**
 * When a service sends its {@link FlagRegistration} (P47, spec §5.4): right after the first
 * refresh, then once per interval, and on every refresh after a failure until one succeeds. It only
 * keeps the schedule and the log rules; the per-stack refreshers send the document, from their own
 * thread, after the fetch.
 *
 * <p>The first failure of a run logs one WARN with an error code only, as {@link FlagSnapshotUpdater}
 * does: never a URL, a message, a body or the token. Later failures of the run log at DEBUG.
 *
 * <p>Called by one refresher thread at a time, never on a request thread.
 */
@Slf4j
public final class FlagRegistrar {

    private final Supplier<FlagRegistration> registration;
    private final String registerToken;
    private final Duration interval;
    private final Clock clock;
    private Instant lastSuccess;
    private boolean failing;

    public FlagRegistrar(Supplier<FlagRegistration> registration, String registerToken, Duration interval,
            Clock clock) {
        this.registration = registration;
        this.registerToken = registerToken == null || registerToken.isBlank() ? null : registerToken.strip();
        this.interval = interval;
        this.clock = clock;
        if (this.registerToken == null) {
            log.info("Flag registration off: no elioo.flags.server.register-token");
        }
    }

    private FlagRegistrar() {
        this.registration = () -> new FlagRegistration("", List.of(), List.of());
        this.registerToken = null;
        this.interval = Duration.ZERO;
        this.clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
    }

    /** A registrar that is never due and logs nothing: the refresher is off, so nothing registers. */
    public static FlagRegistrar off() {
        return new FlagRegistrar();
    }

    /** Whether the refresher should send the registration now. */
    public synchronized boolean due() {
        return registerToken != null
                && (lastSuccess == null || !clock.instant().isBefore(lastSuccess.plus(interval)));
    }

    /** The document as it is now: the gated routes and switches are known once the context is up. */
    public FlagRegistration registration() {
        return registration.get();
    }

    /** The register token, sent as {@code Authorization: Bearer}. Never logged. */
    public String token() {
        return registerToken;
    }

    /** The server accepted the registration: the next one is due after the interval. */
    public synchronized void succeeded() {
        FlagRegistration sent = registration.get();
        lastSuccess = clock.instant();
        failing = false;
        log.info("Flags registered: routes={}, switches={}", sent.routes().size(), sent.switches().size());
    }

    /** The registration failed: it stays due; only the first failure of a run is a WARN. */
    public synchronized void failed(Throwable error) {
        String code = FlagSnapshotUpdater.errorCode(error);
        if (failing) {
            log.debug("Flag registration still failing, retrying on the next refresh: error={}", code);
            return;
        }
        failing = true;
        log.warn("Flag registration failing, retrying on the next refresh: error={}", code);
    }
}
