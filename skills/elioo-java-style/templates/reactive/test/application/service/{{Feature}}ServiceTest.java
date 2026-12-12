package {{root}}.{{feature}}.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import {{root}}.core.idempotency.Claim;
import {{root}}.core.idempotency.IdempotencyKey;
import {{root}}.core.idempotency.IdempotencyPort;
import {{root}}.core.security.Caller;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{owner}}.application.port.in.{{Owner}}UseCase;
import {{root}}.{{owner}}.application.port.in.dto.response.{{Owner}}RefDto;
import {{root}}.{{feature}}.application.mapper.{{Feature}}ResponseMapper;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("{{Feature}}Service")
class {{Feature}}ServiceTest {

    private static final Caller CALLER = new Caller("user-a", Set.of());
    private static final UUID OWNER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID RECORD_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    /** The port is mocked, so the key needs no fingerprint: the service only hands it on. */
    private static final IdempotencyKey KEY =
            IdempotencyKey.of(CALLER.userId(), "key-1", "POST", "/{{resource}}", Map.of(), null);

    @Mock
    private {{Owner}}UseCase {{ownerCamel}}UseCase;
    @Mock
    private {{Feature}}PersistencePort {{featureCamel}}PersistencePort;
    @Mock
    private IdempotencyPort idempotencyPort;
    @Spy
    private {{Feature}}ResponseMapper responseMapper = Mappers.getMapper({{Feature}}ResponseMapper.class);

    @InjectMocks
    private {{Feature}}Service service;

    private void stub{{Owner}}Resolves() {
        when({{ownerCamel}}UseCase.findByIdentity(CALLER.userId())).thenReturn(Mono.just(new {{Owner}}RefDto(OWNER_ID)));
    }

    private void stubKeyIsFree() {
        when(idempotencyPort.claim(KEY)).thenReturn(Mono.just(new Claim.Claimed()));
    }

    private void stubCompletes() {
        when(idempotencyPort.complete(KEY, "{{feature}}", RECORD_ID, 201)).thenReturn(Mono.empty());
    }

    private void stubReplay() {
        when(idempotencyPort.claim(KEY)).thenReturn(Mono.just(new Claim.Replay("{{feature}}", RECORD_ID, 201)));
    }

    private static Create{{Feature}}RequestDto request(String value) {
        return new Create{{Feature}}RequestDto({{Feature}}Type.EXAMPLE, new BigDecimal(value));
    }

    private static {{Feature}} stored(UUID ownerId) {
        return {{Feature}}.restore(RECORD_ID, ownerId, {{Feature}}Type.EXAMPLE, new BigDecimal("120"),
                null, null, null, null, null);
    }

    @Nested
    @DisplayName("create()")
    class Create {

        // The rule lives in the domain ({{Feature}}Test covers its boundaries); here: the service
        // builds through the factory, saves only what the factory accepted, and maps the result.

        @Test
        @DisplayName("persists a valid value for the caller's {{owner}}")
        void persistsValidValue() {
            stubKeyIsFree();
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.create(any({{Feature}}.class))).thenReturn(Mono.just(stored(OWNER_ID)));
            stubCompletes();

            StepVerifier.create(service.create(CALLER, request("120"), KEY))
                    .assertNext(response -> {
                        assertThat(response.id()).isEqualTo(RECORD_ID);
                        assertThat(response.{{ownerCamel}}Id()).isEqualTo(OWNER_ID);
                    })
                    .verifyComplete();

            ArgumentCaptor<{{Feature}}> captor = ArgumentCaptor.forClass({{Feature}}.class);
            verify({{featureCamel}}PersistencePort).create(captor.capture());
            assertThat(captor.getValue().get{{Owner}}Id()).isEqualTo(OWNER_ID);
            assertThat(captor.getValue().getValue()).isEqualByComparingTo("120");
        }

        @Test
        @DisplayName("refuses an invalid value and never touches the port")
        void refusesInvalidValue() {
            stubKeyIsFree();
            stub{{Owner}}Resolves();

            StepVerifier.create(service.create(CALLER, request("0"), KEY))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{FEATURE}}_VALUE_INVALID))
                    .verify();

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }

        @Test
        @DisplayName("errors {{OWNER}}_NOT_FOUND and never touches the port when the {{owner}} is unknown")
        void unknown{{Owner}}() {
            stubKeyIsFree();
            when({{ownerCamel}}UseCase.findByIdentity(CALLER.userId())).thenReturn(Mono.empty());

            StepVerifier.create(service.create(CALLER, request("120"), KEY))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{OWNER}}_NOT_FOUND))
                    .verify();

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }

        // Idempotency-Key (GUIDE §9, accepted: P44): the claim is the first call inside the
        // transaction, complete(…) the last; a replay re-reads through the owner-scoped read.

        @Test
        @DisplayName("claims the key before anything else and completes it last, with the new id and 201")
        void claimsBeforeAnyWriteAndCompletesLast() {
            stubKeyIsFree();
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.create(any({{Feature}}.class))).thenReturn(Mono.just(stored(OWNER_ID)));
            stubCompletes();

            StepVerifier.create(service.create(CALLER, request("120"), KEY))
                    .expectNextCount(1)
                    .verifyComplete();

            InOrder order = inOrder(idempotencyPort, {{ownerCamel}}UseCase, {{featureCamel}}PersistencePort);
            order.verify(idempotencyPort).claim(KEY);
            order.verify({{ownerCamel}}UseCase).findByIdentity(CALLER.userId());
            order.verify({{featureCamel}}PersistencePort).create(any({{Feature}}.class));
            order.verify(idempotencyPort).complete(KEY, "{{feature}}", RECORD_ID, 201);
            order.verifyNoMoreInteractions();
        }

        @Test
        @DisplayName("a replay reads the stored id through the owner-scoped read and writes nothing")
        void replayReadsTheStoredIdAndWritesNothing() {
            stubReplay();
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(RECORD_ID, OWNER_ID))
                    .thenReturn(Mono.just(stored(OWNER_ID)));

            StepVerifier.create(service.create(CALLER, request("120"), KEY))
                    .assertNext(response -> assertThat(response.id()).isEqualTo(RECORD_ID))
                    .verifyComplete();

            verify({{featureCamel}}PersistencePort, never()).create(any());
            verify(idempotencyPort, never()).complete(any(), anyString(), any(), anyInt());
        }

        @Test
        @DisplayName("a replay of a record deleted since is {{FEATURE}}_NOT_FOUND, like any read of it")
        void replayOfDeletedResourceIs404() {
            stubReplay();
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(RECORD_ID, OWNER_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.create(CALLER, request("120"), KEY))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{FEATURE}}_NOT_FOUND))
                    .verify();

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }

        @Test
        @DisplayName("a refused create is never completed: the rollback frees the key, so the retry runs again")
        void refusedCreateIsNeverCompleted() {
            stubKeyIsFree();
            stub{{Owner}}Resolves();

            StepVerifier.create(service.create(CALLER, request("0"), KEY))
                    .expectError(AppException.class)
                    .verify();

            verify(idempotencyPort, never()).complete(any(), anyString(), any(), anyInt());
        }
    }

    @Nested
    @DisplayName("listOwn()")
    class ListOwn {

        @Test
        @DisplayName("reads the caller's {{owner}}'s records of the type and maps each one, in the port's order")
        void readsTheCallersRecords() {
            stub{{Owner}}Resolves();
            {{Feature}} newer = {{Feature}}.create(OWNER_ID, {{Feature}}Type.EXAMPLE, new BigDecimal("80"));
            when({{featureCamel}}PersistencePort.findLiveBy{{Owner}}IdAndType(OWNER_ID, {{Feature}}Type.EXAMPLE))
                    .thenReturn(Flux.just(newer, stored(OWNER_ID)));

            StepVerifier.create(service.listOwn(CALLER, {{Feature}}Type.EXAMPLE))
                    .assertNext(response -> assertThat(response.id()).isEqualTo(newer.getId()))
                    .assertNext(response -> {
                        assertThat(response.id()).isEqualTo(RECORD_ID);
                        assertThat(response.{{ownerCamel}}Id()).isEqualTo(OWNER_ID);
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("errors {{OWNER}}_NOT_FOUND and never reads the port when the {{owner}} is unknown")
        void unknown{{Owner}}() {
            when({{ownerCamel}}UseCase.findByIdentity(CALLER.userId())).thenReturn(Mono.empty());

            StepVerifier.create(service.listOwn(CALLER, {{Feature}}Type.EXAMPLE))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{OWNER}}_NOT_FOUND))
                    .verify();

            verify({{featureCamel}}PersistencePort, never()).findLiveBy{{Owner}}IdAndType(any(), any());
        }
    }

    @Nested
    @DisplayName("getOwn()")
    class GetOwn {

        @Test
        @DisplayName("returns the record when it belongs to the caller's {{owner}}")
        void returnsOwnRecord() {
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(RECORD_ID, OWNER_ID))
                    .thenReturn(Mono.just(stored(OWNER_ID)));

            StepVerifier.create(service.getOwn(CALLER, RECORD_ID))
                    .assertNext(response -> assertThat(response.id()).isEqualTo(RECORD_ID))
                    .verifyComplete();
        }

        @Test
        @DisplayName("is {{FEATURE}}_NOT_FOUND when the id belongs to someone else (the query includes the owner)")
        void anotherOwnersRecordIsNotFound() {
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(RECORD_ID, OWNER_ID)).thenReturn(Mono.empty());

            StepVerifier.create(service.getOwn(CALLER, RECORD_ID))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.{{FEATURE}}_NOT_FOUND))
                    .verify();
        }
    }
}
