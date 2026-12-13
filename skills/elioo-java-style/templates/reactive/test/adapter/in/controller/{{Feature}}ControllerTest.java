package {{root}}.{{feature}}.adapter.in.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import {{root}}.core.adapter.in.web.GlobalExceptionHandler;
import {{root}}.core.config.ClockConfig;
import {{root}}.core.config.LoggingConfig;
import {{root}}.core.idempotency.IdempotencyKey;
import {{root}}.core.idempotency.IdempotencyWebConfig;
import {{root}}.core.security.Caller;
import {{root}}.core.security.CallerWebConfig;
import {{root}}.core.security.SecurityConfig;
import {{root}}.core.security.SecurityErrorWriter;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.application.port.in.{{Feature}}UseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * HTTP binding with the real security chain and error handler (GUIDE §6, §11): the caller comes
 * from a mock JWT ({@code mockJwt()}), the use case is mocked. No server, no database.
 */
@WebFluxTest(controllers = {{Feature}}Controller.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class, IdempotencyWebConfig.class})
@DisplayName("{{Feature}}Controller")
class {{Feature}}ControllerTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final Caller CALLER = new Caller("user-a", Set.of("{{ROLE}}"));
    private static final UUID RECORD_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final String KEY = "0b7c6f1e-8d2a-4c11-9f3e-5a6b7c8d9e0f";

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private {{Feature}}UseCase useCase;

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    private WebTestClient asCaller() {
        return webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject(CALLER.userId()))
                .authorities(new SimpleGrantedAuthority("ROLE_{{ROLE}}")));
    }

    private static {{Feature}}ResponseDto response() {
        return new {{Feature}}ResponseDto(RECORD_ID, null, {{Feature}}Type.EXAMPLE, new BigDecimal("120"), "unit", null);
    }

    @Nested
    @DisplayName("POST")
    class Create {

        @Test
        @DisplayName("wraps the created record in a 201 envelope, for the token's subject")
        void returnsCreatedEnvelope() {
            when(useCase.create(eq(CALLER), any(Create{{Feature}}RequestDto.class), any(IdempotencyKey.class)))
                    .thenReturn(Mono.just(response()));

            asCaller().post().uri(URI)
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "type": "EXAMPLE", "value": 120 }
                            """)
                    .exchange()
                    .expectStatus().isCreated()
                    .expectBody()
                    .jsonPath("$.success").isEqualTo(true)
                    .jsonPath("$.data.id").isEqualTo(RECORD_ID.toString());
        }

        @Test
        @DisplayName("a body that breaks its shape is 400 FIELD_INVALID and never reaches the use case")
        void invalidBodyIs400() {
            asCaller().post().uri(URI)
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "type": "EXAMPLE", "value": -1 }
                            """)
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");

            verify(useCase, never()).create(any(), any(), any());
        }

        @Test
        @DisplayName("the use case's AppException keeps its code")
        void propagatesError() {
            when(useCase.create(eq(CALLER), any(), any())).thenReturn(Mono.error(new AppException(ErrorCode.{{OWNER}}_NOT_FOUND)));

            asCaller().post().uri(URI)
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "type": "EXAMPLE", "value": 120 }
                            """)
                    .exchange()
                    .expectStatus().isNotFound()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("{{OWNER}}_NOT_FOUND");
        }

        @Test
        @DisplayName("without an Idempotency-Key it is 400 FIELD_REQUIRED and the use case is never called (accepted: P44)")
        void missingKeyIs400() {
            asCaller().post().uri(URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            { "type": "EXAMPLE", "value": 120 }
                            """)
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("FIELD_REQUIRED");

            verify(useCase, never()).create(any(), any(), any());
        }

        @Test
        @DisplayName("without a token it is 401 and the use case is never called")
        void noTokenIs401() {
            webTestClient.post().uri(URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{}")
                    .exchange()
                    .expectStatus().isUnauthorized();

            verify(useCase, never()).create(any(), any(), any());
        }

        @Test
        @DisplayName("with a token for another role it is 403 and the use case is never called (accepted: P20)")
        void otherRoleIs403() {
            webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject(CALLER.userId()))
                            .authorities(new SimpleGrantedAuthority("ROLE_NOT_{{ROLE}}")))
                    .post().uri(URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{}")
                    .exchange()
                    .expectStatus().isForbidden();

            verify(useCase, never()).create(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("GET")
    class ListOwn {

        @Test
        @DisplayName("wraps the records of the type in a 200 envelope with meta.pagination, for the token's subject")
        void returnsOwnRecords() {
            when(useCase.listOwn(CALLER, {{Feature}}Type.EXAMPLE)).thenReturn(Flux.just(response(), response()));

            asCaller().get().uri(URI + "?type=EXAMPLE")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.success").isEqualTo(true)
                    .jsonPath("$.data.length()").isEqualTo(2)
                    .jsonPath("$.data[0].id").isEqualTo(RECORD_ID.toString())
                    .jsonPath("$.meta.pagination.totalElements").isEqualTo(2)
                    .jsonPath("$.meta.pagination.totalPages").isEqualTo(1);
        }

        @Test
        @DisplayName("without its type it is 400 REQUEST_INVALID and the use case is never called")
        void missingTypeIs400() {
            asCaller().get().uri(URI)
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");

            verify(useCase, never()).listOwn(any(), any());
        }
    }

    @Nested
    @DisplayName("GET /{id}")
    class GetOwn {

        @Test
        @DisplayName("wraps the caller's record in a 200 envelope")
        void returnsOwnRecord() {
            when(useCase.getOwn(CALLER, RECORD_ID)).thenReturn(Mono.just(response()));

            asCaller().get().uri(URI + "/" + RECORD_ID)
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.data.id").isEqualTo(RECORD_ID.toString());
        }
    }
}
