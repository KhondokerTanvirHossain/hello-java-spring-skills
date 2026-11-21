package {{root}}.{{feature}}.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.application.port.in.{{Feature}}UseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("{{Feature}}Controller")
class {{Feature}}ControllerTest {

    private static final String IDENTITY = "user-a";
    private static final UUID RECORD_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");

    @Mock
    private {{Feature}}UseCase useCase;

    @InjectMocks
    private {{Feature}}Controller controller;

    @Nested
    @DisplayName("create()")
    class Create {

        @Test
        @DisplayName("wraps the created record in a 201 envelope")
        void returnsCreatedEnvelope() {
            // Given
            {{Feature}}ResponseDto created = new {{Feature}}ResponseDto(RECORD_ID, null, {{Feature}}Type.EXAMPLE,
                    new BigDecimal("120"), "unit", null);
            when(useCase.create(eq(IDENTITY), any(Create{{Feature}}RequestDto.class)))
                    .thenReturn(Mono.just(created));

            // When & Then
            StepVerifier.create(controller.create(IDENTITY,
                            new Create{{Feature}}RequestDto({{Feature}}Type.EXAMPLE, new BigDecimal("120"))))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
                        assertThat(response.getBody()).isNotNull();
                        assertThat(response.getBody().isSuccess()).isTrue();
                        assertThat(response.getBody().getData().id()).isEqualTo(RECORD_ID);
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("propagates the use case's AppException untouched")
        void propagatesError() {
            when(useCase.create(eq(IDENTITY), any()))
                    .thenReturn(Mono.error(new AppException(ErrorCode.{{OWNER}}_NOT_FOUND)));

            StepVerifier.create(controller.create(IDENTITY, new Create{{Feature}}RequestDto({{Feature}}Type.EXAMPLE, BigDecimal.ONE)))
                    .expectErrorMatches(e -> e instanceof AppException ae
                            && ae.getErrorCode() == ErrorCode.{{OWNER}}_NOT_FOUND)
                    .verify();
        }
    }

    @Nested
    @DisplayName("getOwn()")
    class GetOwn {

        @Test
        @DisplayName("wraps the caller's record in a 200 envelope")
        void returnsOwnRecord() {
            when(useCase.getOwn(IDENTITY, RECORD_ID)).thenReturn(Mono.just(new {{Feature}}ResponseDto(
                    RECORD_ID, null, {{Feature}}Type.EXAMPLE, new BigDecimal("120"), "unit", null)));

            StepVerifier.create(controller.getOwn(IDENTITY, RECORD_ID))
                    .assertNext(response -> {
                        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
                        assertThat(response.getBody()).isNotNull();
                        assertThat(response.getBody().getData().id()).isEqualTo(RECORD_ID);
                    })
                    .verifyComplete();
        }
    }
}
