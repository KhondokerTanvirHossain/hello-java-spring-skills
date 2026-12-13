package com.elioo.audit.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.store.AuditQueries;

/** CSV exports, which each hold a pooled connection while they stream, run two at a time at most. */
@DisplayName("AuditSearchController")
class AuditSearchControllerTest {

    private static final TestingAuthenticationToken AUDITOR = new TestingAuthenticationToken("auditor-1", "n/a");
    private static final Map<String, String> QUERY = Map.of("subjectId", UUID.randomUUID().toString());

    private final ConsoleAuditor auditor = mock(ConsoleAuditor.class);
    private final AuditSearchController controller = new AuditSearchController(auditor, mock(AuditQueries.class),
            Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC));

    @Test
    @DisplayName("a third export while two stream is a 409, unrecorded; once one has streamed, the next one runs")
    void thirdConcurrentExportIsRefused() throws IOException {
        ResponseEntity<StreamingResponseBody> first = controller.export(QUERY, AUDITOR, new MockHttpServletRequest());
        controller.export(QUERY, AUDITOR, new MockHttpServletRequest());

        assertThatThrownBy(() -> controller.export(QUERY, AUDITOR, new MockHttpServletRequest()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(auditor, times(2)).record(eq(ConsoleAuditor.Action.EXPORT), isNull(), eq("auditor-1"), any(), any(), any());

        first.getBody().writeTo(new ByteArrayOutputStream());

        assertThat(controller.export(QUERY, AUDITOR, new MockHttpServletRequest()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("an export whose console row cannot be written gives its permit back")
    void failedRecordReleasesThePermit() {
        doThrow(new IllegalStateException("console row refused")).when(auditor)
                .record(any(), any(), any(), any(), any(), any());
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> controller.export(QUERY, AUDITOR, new MockHttpServletRequest())).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("exports whose async request ends before their body runs (timeout, refused task) give their permits back")
    void exportThatNeverStartsReleasesItsPermit() {
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            controller.export(QUERY, AUDITOR, request);
            completes(request);
        }

        // Both permits are free again: two more run, a third is refused.
        controller.export(QUERY, AUDITOR, new MockHttpServletRequest());
        controller.export(QUERY, AUDITOR, new MockHttpServletRequest());
        assertThatThrownBy(() -> controller.export(QUERY, AUDITOR, new MockHttpServletRequest()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    @DisplayName("an export that streamed and then completes gives its permit back once, not twice")
    void normalExportReleasesExactlyOnce() throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        controller.export(QUERY, AUDITOR, request).getBody().writeTo(new ByteArrayOutputStream());
        completes(request);
        completes(request);

        // Exactly EXPORTS permits: two exports run, the third is refused (an over-release would admit it).
        controller.export(QUERY, AUDITOR, new MockHttpServletRequest());
        controller.export(QUERY, AUDITOR, new MockHttpServletRequest());
        assertThatThrownBy(() -> controller.export(QUERY, AUDITOR, new MockHttpServletRequest()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        refused -> assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    /** What Spring MVC does when the request's async processing is over, whichever way it ended. */
    private static void completes(MockHttpServletRequest request) {
        new ExportPermitInterceptor().afterCompletion(new ServletWebRequest(request), () -> null);
    }
}
