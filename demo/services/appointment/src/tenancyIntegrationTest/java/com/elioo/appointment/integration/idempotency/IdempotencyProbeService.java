package com.elioo.appointment.integration.idempotency;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.core.idempotency.Claim;
import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.idempotency.IdempotencyPort;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.TestTenancy;
import com.elioo.appointment.integration.idempotency.IdempotencyProbeRoute.ProbeCommand;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * The use case behind {@link IdempotencyProbeRoute}, written as a slice's would be (P44): claim
 * first, in the use case's reactive transaction; then the write; then {@code complete(…)}. A replay
 * reads the recorded row back by id.
 *
 * <p>The test steers the next request: {@link #holdNext()} keeps its transaction open after the
 * write (a delay, never a blocked thread), {@link #failNext()} fails with {@code CONFLICT} after the
 * write, and {@link #skipCompleteNext()} leaves out {@code complete(…)}. Each is read and reset when
 * a request enters, so only the next request sees it. {@link #claims()} gets a permit per fresh
 * claim, so a test can send a concurrent retry, or drop the first request, once it holds its key.
 * The steering goes through methods, never fields: the bean the test holds is the transactional
 * proxy.
 */
@TestComponent
@RequiredArgsConstructor
public class IdempotencyProbeService {

    /**
     * The test's own table, created and dropped by the test: in the service's schema; with tenants in schemas of their
     * own (P51), in the tenant's, found through the tenant transaction's search path.
     */
    public static final String TABLE = TestTenancy.placesTenants() ? "idem_probe" : "appointment.idem_probe";
    public static final String RESULT_TYPE = "probe";

    private final IdempotencyPort idempotency;
    private final DatabaseClient databaseClient;
    private final AtomicReference<Duration> holdNext = new AtomicReference<>();
    private final AtomicBoolean failNext = new AtomicBoolean();
    private final AtomicBoolean skipCompleteNext = new AtomicBoolean();
    private final Semaphore claims = new Semaphore(0);

    /** What the route answers: the probe's id and the status to answer with. */
    public record Created(UUID id, int statusCode) { }

    @Transactional
    public Mono<Created> create(Caller caller, UUID groupId, ProbeCommand command, IdempotencyKey key) {
        Duration hold = holdNext.getAndSet(null);
        boolean fail = failNext.getAndSet(false);
        boolean skipComplete = skipCompleteNext.getAndSet(false);

        return idempotency.claim(key).flatMap(claim -> {
            if (claim instanceof Claim.Replay replay) {
                return databaseClient.sql("SELECT id FROM " + TABLE + " WHERE id = :id")
                        .bind("id", replay.resultId())
                        .map(row -> row.get("id", UUID.class))
                        .one()
                        .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.NOT_FOUND)))
                        .map(id -> new Created(id, replay.statusCode()));
            }
            claims.release();

            UUID id = Ids.newId();
            return databaseClient.sql("INSERT INTO " + TABLE + " (id, group_id, label) VALUES (:id, :groupId, :label)")
                    .bind("id", id)
                    .bind("groupId", groupId)
                    .bind("label", command.label())
                    .then()
                    .then(hold == null ? Mono.<Void>empty() : Mono.delay(hold).then())
                    .then(fail ? Mono.<Void>error(() -> new AppException(ErrorCode.CONFLICT)) : Mono.<Void>empty())
                    .then(skipComplete ? Mono.<Void>empty() : idempotency.complete(key, RESULT_TYPE, id, 201))
                    .thenReturn(new Created(id, 201));
        });
    }

    public AtomicReference<Duration> holdNext() {
        return holdNext;
    }

    public AtomicBoolean failNext() {
        return failNext;
    }

    public AtomicBoolean skipCompleteNext() {
        return skipCompleteNext;
    }

    public Semaphore claims() {
        return claims;
    }
}
