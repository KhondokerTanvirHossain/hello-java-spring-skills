package {{root}}.{{feature}}.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import {{root}}.core.security.Caller;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{owner}}.application.port.in.{{Owner}}UseCase;
import {{root}}.{{owner}}.application.port.in.dto.response.{{Owner}}RefDto;
import {{root}}.{{feature}}.application.mapper.{{Feature}}ResponseMapper;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

@ExtendWith(MockitoExtension.class)
@DisplayName("{{Feature}}Service")
class {{Feature}}ServiceTest {

    private static final Caller CALLER = new Caller("user-a", Set.of());
    private static final UUID OWNER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID RECORD_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");

    @Mock
    private {{Owner}}UseCase {{ownerCamel}}UseCase;
    @Mock
    private {{Feature}}PersistencePort {{featureCamel}}PersistencePort;
    @Spy
    private {{Feature}}ResponseMapper responseMapper = Mappers.getMapper({{Feature}}ResponseMapper.class);

    @InjectMocks
    private {{Feature}}Service service;

    private void stub{{Owner}}Resolves() {
        when({{ownerCamel}}UseCase.findByIdentity(CALLER.userId())).thenReturn(new {{Owner}}RefDto(OWNER_ID));
    }

    private static Create{{Feature}}RequestDto request(String value) {
        return new Create{{Feature}}RequestDto({{Feature}}Type.EXAMPLE, new BigDecimal(value));
    }

    private static {{Feature}} stored(UUID ownerId) {
        return {{Feature}}.restore(RECORD_ID, ownerId, {{Feature}}Type.EXAMPLE, new BigDecimal("120"),
                null, null, null, null, null);
    }

    private static ErrorCode codeOf(Throwable e) {
        return ((AppException) e).getErrorCode();
    }

    @Nested
    @DisplayName("create()")
    class Create {

        // The rule lives in the domain ({{Feature}}Test covers its boundaries); here: the service
        // builds through the factory, saves only what the factory accepted, and maps the result.

        @Test
        @DisplayName("persists a valid value for the caller's {{owner}}")
        void persistsValidValue() {
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.create(any({{Feature}}.class))).thenReturn(stored(OWNER_ID));

            {{Feature}}ResponseDto response = service.create(CALLER, request("120"));

            assertThat(response.id()).isEqualTo(RECORD_ID);
            assertThat(response.{{ownerCamel}}Id()).isEqualTo(OWNER_ID);
            ArgumentCaptor<{{Feature}}> captor = ArgumentCaptor.forClass({{Feature}}.class);
            verify({{featureCamel}}PersistencePort).create(captor.capture());
            assertThat(captor.getValue().get{{Owner}}Id()).isEqualTo(OWNER_ID);
            assertThat(captor.getValue().getValue()).isEqualByComparingTo("120");
        }

        @Test
        @DisplayName("refuses an invalid value and never touches the port")
        void refusesInvalidValue() {
            stub{{Owner}}Resolves();

            assertThatThrownBy(() -> service.create(CALLER, request("0")))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.{{FEATURE}}_VALUE_INVALID));

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }

        @Test
        @DisplayName("errors {{OWNER}}_NOT_FOUND and never touches the port when the {{owner}} is unknown")
        void unknown{{Owner}}() {
            when({{ownerCamel}}UseCase.findByIdentity(CALLER.userId()))
                    .thenThrow(new AppException(ErrorCode.{{OWNER}}_NOT_FOUND));

            assertThatThrownBy(() -> service.create(CALLER, request("120")))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.{{OWNER}}_NOT_FOUND));

            verify({{featureCamel}}PersistencePort, never()).create(any());
        }
    }

    @Nested
    @DisplayName("listOwn()")
    class ListOwn {

        @Test
        @DisplayName("reads the caller's {{owner}}'s records of the type, with the caller's page, and maps each one")
        void readsTheCallersPage() {
            stub{{Owner}}Resolves();
            Pageable pageable = PageRequest.of(0, 20, Sort.by("createdAt").descending());
            when({{featureCamel}}PersistencePort.findLiveBy{{Owner}}IdAndType(OWNER_ID, {{Feature}}Type.EXAMPLE, pageable))
                    .thenReturn(new PageImpl<>(List.of(stored(OWNER_ID)), pageable, 1));

            Page<{{Feature}}ResponseDto> page = service.listOwn(CALLER, {{Feature}}Type.EXAMPLE, pageable);

            assertThat(page.getContent()).extracting({{Feature}}ResponseDto::id).containsExactly(RECORD_ID);
            assertThat(page.getTotalElements()).isEqualTo(1);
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
                    .thenReturn(Optional.of(stored(OWNER_ID)));

            assertThat(service.getOwn(CALLER, RECORD_ID).id()).isEqualTo(RECORD_ID);
        }

        @Test
        @DisplayName("is {{FEATURE}}_NOT_FOUND when the id belongs to someone else (the query includes the owner)")
        void anotherOwnersRecordIsNotFound() {
            stub{{Owner}}Resolves();
            when({{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(RECORD_ID, OWNER_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.getOwn(CALLER, RECORD_ID))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.{{FEATURE}}_NOT_FOUND));
        }
    }
}
