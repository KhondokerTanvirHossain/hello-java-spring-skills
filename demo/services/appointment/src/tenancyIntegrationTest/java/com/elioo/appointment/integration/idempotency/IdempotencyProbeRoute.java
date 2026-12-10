package com.elioo.appointment.integration.idempotency;

import java.util.Map;
import java.util.UUID;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.idempotency.IdempotencyKey;
import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.security.Caller;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * A test-only idempotent create (P44), so the kit's Idempotency-Key runs without a slice. A
 * {@code @TestComponent}: component scanning skips it, and only a test that imports it has the route.
 */
@TestComponent
@RestController
@RequiredArgsConstructor
public class IdempotencyProbeRoute {

    /** Under the kit-test role kit-a (never a real service role). */
    public static final String PATH = "/api/v1/test/kit-a/groups/{groupId}/probes";

    private final IdempotencyProbeService service;

    /** The probe's command; {@code note} is optional, so a body can carry its fields in either order. */
    public record ProbeCommand(String label, String note) { }

    @PostMapping(PATH)
    public Mono<ResponseEntity<ApiResponse<Map<String, UUID>>>> create(Caller caller, @PathVariable UUID groupId,
                                                                       IdempotencyKey key, @RequestBody ProbeCommand command) {
        return service.create(caller, groupId, command, key.withCommand(command))
                .map(created -> ResponseEntity.status(created.statusCode())
                        .body(ApiResponse.created(Map.of("id", created.id()), null)));
    }
}
