package {{root}}.{{feature}}.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{owner}}.application.port.in.{{Owner}}UseCase;
import {{root}}.{{owner}}.domain.{{Owner}};
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("{{Feature}}Service")
class {{Feature}}ServiceTest {

    private static final String IDENTITY = "AB123456789";
    private static final String OWNER_ID = "{{ownerCamel}}-1";
    private static final Instant NOW = Instant.parse("2026-11-21T08:00:00Z");

    @Mock
    private {{Owner}}UseCase {{ownerCamel}}UseCase;
    @Mock
    private {{Feature}}PersistencePort {{featureCamel}}PersistencePort;

    private {{Feature}}Service service;

    @BeforeEach
    void setUp() {
        // A fixed clock: a time rule is testable at its exact boundary (GUIDE §5).
        service = new {{Feature}}Service({{ownerCamel}}UseCase, {{featureCamel}}PersistencePort,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void stub{{Owner}}Resolves() {
        when({{ownerCamel}}UseCase.findByIdentity(IDENTITY))
                .thenReturn(Mono.just({{Owner}}.builder().id(OWNER_ID).build()));
    }

    private Create{{Feature}}RequestDto request(String value) {
        return Create{{Feature}}RequestDto.builder()
                .type({{Feature}}Type.EXAMPLE)
                .value(new BigDecimal(value))
                .build();
    }

    @Nested
    @DisplayName("create()")
    class Create {

        // The rule in both directions, written before the code.

        @Test
        @DisplayName("persists a valid value with the {{owner}} FK and the creator")
        void persistsValidValue() {
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.create(any({{Feature}}.class)))
                    .thenAnswer(inv -> {
                        // A new object with the id assigned; the argument is never mutated,
                        // so the captor below still sees what the service built.
                        {{Feature}} arg = inv.getArgument(0, {{Feature}}.class);
                        return Mono.just({{Feature}}.builder()
                                .id("generated-id")
                                .{{ownerCamel}}Id(arg.get{{Owner}}Id())
                                .type(arg.getType())
                                .value(arg.getValue())
                                .createdBy(arg.getCreatedBy())
                                .createdAt(arg.getCreatedAt())
                                .build());
                    });

            StepVerifier.create(service.create(IDENTITY, request("120")))
                    .assertNext(response -> {
                        assertThat(response.getId()).isEqualTo("generated-id");
                        assertThat(response.get{{Owner}}Id()).isEqualTo(OWNER_ID);
                    })
                    .verifyComplete();

            ArgumentCaptor<{{Feature}}> captor = ArgumentCaptor.forClass({{Feature}}.class);
            verify({{featureCamel}}PersistencePort).create(captor.capture());
            assertThat(captor.getValue().getCreatedBy()).isEqualTo(OWNER_ID);
            assertThat(captor.getValue().getCreatedAt()).isEqualTo(NOW);
        }

        @Test
        @DisplayName("rejects a value above the type's maximum and never touches the port")
        void rejectsValueAboveMaximum() {
            stub{{Owner}}Resolves();

            StepVerifier.create(service.create(IDENTITY, request("1000.01")))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{FEATURE}}_VALUE_INVALID))
                    .verify();

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }

        @Test
        @DisplayName("errors {{OWNER}}_NOT_FOUND and never touches the port when the {{owner}} is unknown")
        void unknown{{Owner}}() {
            when({{ownerCamel}}UseCase.findByIdentity(IDENTITY)).thenReturn(Mono.empty());

            StepVerifier.create(service.create(IDENTITY, request("120")))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{OWNER}}_NOT_FOUND))
                    .verify();

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }
    }
}
