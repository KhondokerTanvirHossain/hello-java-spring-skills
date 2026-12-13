package com.elioo.audit.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.servlet.ModelAndView;

import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.console.ConsoleAuditor;

/**
 * Verifications each hold a pooled connection while they walk a stream: one of every stream at a time, and
 * {@value VerifyController#ENTITY_VERIFIES} of an entity; one more of either kind is asked to wait (409), unrecorded.
 */
@DisplayName("VerifyController")
class VerifyControllerTest {

    private static final TestingAuthenticationToken AUDITOR = new TestingAuthenticationToken("auditor-1", "n/a");
    private static final VerificationReport INTACT = new VerificationReport(true, Instant.parse("2026-12-06T10:00:00Z"),
            List.of());

    private final ConsoleAuditor auditor = mock(ConsoleAuditor.class);
    private final ChainVerifier verifier = mock(ChainVerifier.class);
    private final VerifyController controller = new VerifyController(auditor, verifier);

    @Test
    @DisplayName("a third entity verify while two run is a 409, unrecorded; a verify of every stream still runs; once one"
            + " entity verify ends, the next one runs")
    void thirdConcurrentEntityVerifyIsRefused() throws Exception {
        CountDownLatch running = new CountDownLatch(VerifyController.ENTITY_VERIFIES);
        CountDownLatch finish = new CountDownLatch(1);
        when(verifier.verifyEntity(eq("Booking"), any(UUID.class), isNull())).thenAnswer(call -> {
            running.countDown();
            assertThat(finish.await(10, TimeUnit.SECONDS)).as("the test let the verify finish").isTrue();
            return INTACT;
        });
        when(verifier.verifyAll()).thenReturn(INTACT);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ModelAndView> first = executor.submit(this::verifyEntity);
            Future<ModelAndView> second = executor.submit(this::verifyEntity);
            assertThat(running.await(10, TimeUnit.SECONDS)).as("both entity verifies are running").isTrue();

            ModelAndView third = verifyEntity();

            assertThat(third.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(third.getModel()).containsKey("error").doesNotContainKey("outcome");
            verify(auditor, times(VerifyController.ENTITY_VERIFIES)).record(eq(ConsoleAuditor.Action.VERIFY), isNull(),
                    eq("auditor-1"), any(), isNull(), any());
            assertThat(controller.verify(null, null, null, AUDITOR).getStatus())
                    .as("a verify of every stream has its own permit").isNull();

            finish.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).getStatus()).isNull();
            assertThat(second.get(10, TimeUnit.SECONDS).getStatus()).isNull();
        }
        ModelAndView next = verifyEntity();
        assertThat(next.getStatus()).isNull();
        assertThat(next.getModel()).containsKey("outcome");
    }

    @Test
    @DisplayName("an entity verify that fails gives its permit back")
    void failedEntityVerifyReleasesItsPermit() {
        when(verifier.verifyEntity(eq("Booking"), any(UUID.class), isNull()))
                .thenThrow(new IllegalStateException("database gone"));

        for (int i = 0; i <= VerifyController.ENTITY_VERIFIES; i++) {
            try {
                verifyEntity();
            } catch (IllegalStateException expected) {
                // The failure is the verifier's; the permit is what is checked.
            }
        }
        doReturn(INTACT).when(verifier).verifyEntity(eq("Booking"), any(UUID.class), isNull());

        assertThat(verifyEntity().getStatus()).isNull();
    }

    private ModelAndView verifyEntity() {
        return controller.verify("Booking", UUID.randomUUID().toString(), null, AUDITOR);
    }
}
