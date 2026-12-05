package {{root}}.{{feature}}.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.application.port.in.dto.request.Apply{{Source}}ChangeRequestDto;
import {{root}}.{{feature}}.application.port.out.{{Source}}ViewPort;
import {{root}}.{{feature}}.domain.{{Source}}View;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("Apply{{Source}}ChangeService")
class Apply{{Source}}ChangeServiceTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID OWNER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");

    @Mock
    private {{Source}}ViewPort {{sourceCamel}}ViewPort;

    @InjectMocks
    private Apply{{Source}}ChangeService service;

    @Test
    @DisplayName("DELETED marks the copy deleted at the event's version and upserts nothing")
    void deletedMarks() {
        when({{sourceCamel}}ViewPort.markDeleted(ID, 4L)).thenReturn(Mono.just(true));

        StepVerifier.create(service.apply(new Apply{{Source}}ChangeRequestDto(ID, 4, true, null, null)))
                .verifyComplete();

        verify({{sourceCamel}}ViewPort).markDeleted(ID, 4L);
        verify({{sourceCamel}}ViewPort, never()).upsert(any());
    }

    @Test
    @DisplayName("any other change upserts the copy built from the event")
    void otherwiseUpserts() {
        when({{sourceCamel}}ViewPort.upsert(any({{Source}}View.class))).thenReturn(Mono.just(true));

        StepVerifier.create(service.apply(new Apply{{Source}}ChangeRequestDto(ID, 2, false, OWNER_ID, "EXAMPLE")))
                .verifyComplete();

        ArgumentCaptor<{{Source}}View> captor = ArgumentCaptor.forClass({{Source}}View.class);
        verify({{sourceCamel}}ViewPort).upsert(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(ID);
        assertThat(captor.getValue().getVersion()).isEqualTo(2L);
        assertThat(captor.getValue().get{{Owner}}Id()).isEqualTo(OWNER_ID);
        assertThat(captor.getValue().getType()).isEqualTo("EXAMPLE");
        verify({{sourceCamel}}ViewPort, never()).markDeleted(any(), anyLong());
    }

    @Test
    @DisplayName("an older or repeated event the copy ignores is not an error")
    void ignoredIsNotAnError() {
        when({{sourceCamel}}ViewPort.upsert(any({{Source}}View.class))).thenReturn(Mono.just(false));

        StepVerifier.create(service.apply(new Apply{{Source}}ChangeRequestDto(ID, 2, false, OWNER_ID, "EXAMPLE")))
                .verifyComplete();
    }

    @Test
    @DisplayName("a version below 1 is FIELD_INVALID and never reaches the port, deleted or not")
    void invalidVersionRefused() {
        StepVerifier.create(service.apply(new Apply{{Source}}ChangeRequestDto(ID, 0, false, OWNER_ID, "EXAMPLE")))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();
        StepVerifier.create(service.apply(new Apply{{Source}}ChangeRequestDto(ID, 0, true, null, null)))
                .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID))
                .verify();

        verifyNoInteractions({{sourceCamel}}ViewPort);
    }
}
