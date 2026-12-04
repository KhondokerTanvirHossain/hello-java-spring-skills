package {{root}}.{{feature}}.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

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

/**
 * HTTP binding with the real security chain and error handler (GUIDE §6, §11): the caller comes
 * from a mock JWT ({@code jwt()}), the use case is mocked. No server, no database.
 *
 * <p>{@code @WebMvcTest} loads controllers, advice, filters and MVC configurers only: the kit's
 * security chain ({@link SecurityConfig}, {@link SecurityErrorWriter}) and the {@link ClockConfig}
 * and {@link LoggingConfig} beans the kit's filters need are imported by hand, or the chain is
 * Boot's default one and the test proves nothing about the service's.
 */
@WebMvcTest(controllers = {{Feature}}Controller.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class, IdempotencyWebConfig.class})
@DisplayName("{{Feature}}Controller")
class {{Feature}}ControllerTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final Caller CALLER = new Caller("user-a", Set.of("{{ROLE}}"));
    private static final UUID RECORD_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final String KEY = "0b7c6f1e-8d2a-4c11-9f3e-5a6b7c8d9e0f";
    private static final String VALID_BODY = """
            { "type": "EXAMPLE", "value": 120 }
            """;

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private {{Feature}}UseCase useCase;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private static RequestPostProcessor asCaller() {
        return jwt().jwt(token -> token.subject(CALLER.userId()))
                .authorities(new SimpleGrantedAuthority("ROLE_{{ROLE}}"));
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
                    .thenReturn(response());

            MvcTestResult result = mvc.post().uri(URI).with(asCaller())
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(VALID_BODY)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.CREATED);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.success", value -> assertThat(value).isEqualTo(true))
                    .hasPathSatisfying("$.data.id", value -> assertThat(value).isEqualTo(RECORD_ID.toString()));
        }

        @Test
        @DisplayName("a body that breaks its shape is 400 FIELD_INVALID and never reaches the use case")
        void invalidBodyIs400() {
            MvcTestResult result = mvc.post().uri(URI).with(asCaller())
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            { "type": "EXAMPLE", "value": -1 }
                            """)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_INVALID");
            verify(useCase, never()).create(any(), any(), any());
        }

        @Test
        @DisplayName("the use case's AppException keeps its code")
        void propagatesError() {
            when(useCase.create(eq(CALLER), any(), any())).thenThrow(new AppException(ErrorCode.{{OWNER}}_NOT_FOUND));

            MvcTestResult result = mvc.post().uri(URI).with(asCaller())
                    .header(IdempotencyKey.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(VALID_BODY)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("{{OWNER}}_NOT_FOUND");
        }

        @Test
        @DisplayName("without an Idempotency-Key it is 400 FIELD_REQUIRED and the use case is never called (accepted: P44)")
        void missingKeyIs400() {
            MvcTestResult result = mvc.post().uri(URI).with(asCaller())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(VALID_BODY)
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
            assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_REQUIRED");
            verify(useCase, never()).create(any(), any(), any());
        }

        @Test
        @DisplayName("without a token it is 401 and the use case is never called")
        void noTokenIs401() {
            MvcTestResult result = mvc.post().uri(URI)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.UNAUTHORIZED);
            verify(useCase, never()).create(any(), any(), any());
        }

        @Test
        @DisplayName("with a token for another role it is 403 and the use case is never called (accepted: P20)")
        void otherRoleIs403() {
            MvcTestResult result = mvc.post().uri(URI)
                    .with(jwt().jwt(token -> token.subject(CALLER.userId()))
                            .authorities(new SimpleGrantedAuthority("ROLE_NOT_{{ROLE}}")))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}")
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
            verify(useCase, never()).create(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("GET")
    class ListOwn {

        @Test
        @DisplayName("passes the query's page, size and sort to the use case and answers meta.pagination for that page")
        void bindsThePage() {
            when(useCase.listOwn(eq(CALLER), eq({{Feature}}Type.EXAMPLE), any(Pageable.class)))
                    .thenAnswer(call -> new PageImpl<>(List.of(response()), call.getArgument(2), 3));

            MvcTestResult result = mvc.get().uri(URI + "?type=EXAMPLE&page=1&size=2&sort=value,asc").with(asCaller())
                    .exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
            assertThat(result).bodyJson()
                    .hasPathSatisfying("$.data[0].id", value -> assertThat(value).isEqualTo(RECORD_ID.toString()))
                    .hasPathSatisfying("$.meta.pagination.offset", value -> assertThat(value).isEqualTo(1))
                    .hasPathSatisfying("$.meta.pagination.limit", value -> assertThat(value).isEqualTo(2))
                    .hasPathSatisfying("$.meta.pagination.totalElements", value -> assertThat(value).isEqualTo(3))
                    .hasPathSatisfying("$.meta.pagination.totalPages", value -> assertThat(value).isEqualTo(2));
            ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
            verify(useCase).listOwn(eq(CALLER), eq({{Feature}}Type.EXAMPLE), pageable.capture());
            assertThat(pageable.getValue().getPageNumber()).isEqualTo(1);
            assertThat(pageable.getValue().getPageSize()).isEqualTo(2);
            assertThat(pageable.getValue().getSort()).isEqualTo(Sort.by("value").ascending());
        }

        @Test
        @DisplayName("without a sort, the newest records come first")
        void newestFirstByDefault() {
            when(useCase.listOwn(eq(CALLER), eq({{Feature}}Type.EXAMPLE), any(Pageable.class)))
                    .thenAnswer(call -> new PageImpl<>(List.of(), call.getArgument(2), 0));

            assertThat(mvc.get().uri(URI + "?type=EXAMPLE").with(asCaller()).exchange()).hasStatus(HttpStatus.OK);

            ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
            verify(useCase).listOwn(eq(CALLER), eq({{Feature}}Type.EXAMPLE), pageable.capture());
            assertThat(pageable.getValue().getSort()).isEqualTo(Sort.by("createdAt").descending());
        }
    }

    @Nested
    @DisplayName("GET /{id}")
    class GetOwn {

        @Test
        @DisplayName("wraps the caller's record in a 200 envelope")
        void returnsOwnRecord() {
            when(useCase.getOwn(CALLER, RECORD_ID)).thenReturn(response());

            MvcTestResult result = mvc.get().uri(URI + "/" + RECORD_ID).with(asCaller()).exchange();

            assertThat(result).hasStatus(HttpStatus.OK);
            assertThat(result).bodyJson().extractingPath("$.data.id").isEqualTo(RECORD_ID.toString());
        }
    }
}
