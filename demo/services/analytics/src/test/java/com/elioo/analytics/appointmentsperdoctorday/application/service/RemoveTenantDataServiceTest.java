package com.elioo.analytics.appointmentsperdoctorday.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import com.elioo.analytics.appointmentsperdoctorday.application.port.out.TenantDataPersistencePort;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Removing a tenant's rows (P52, R19): the service names the tenant, the port deletes. The port is mocked; the
 * row-level security is the integration test's.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RemoveTenantDataService")
class RemoveTenantDataServiceTest {

    @Mock
    private TenantDataPersistencePort port;

    @InjectMocks
    private RemoveTenantDataService service;

    /** Runs {@code action} with the service's logger at DEBUG and answers what it logged. */
    private static List<ILoggingEvent> loggedWhile(Runnable action) {
        Logger serviceLog = (Logger) LoggerFactory.getLogger(RemoveTenantDataService.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        Level level = serviceLog.getLevel();
        serviceLog.setLevel(Level.DEBUG);
        logged.start();
        serviceLog.addAppender(logged);
        try {
            action.run();
        } finally {
            serviceLog.detachAppender(logged);
            serviceLog.setLevel(level);
        }
        return logged.list;
    }

    @Test
    @DisplayName("hands the tenant to the port and answers the rows deleted")
    void removesTheTenantsRows() {
        when(port.removeTenantRows("north-clinic")).thenReturn(Mono.just(7));

        StepVerifier.create(service.remove("north-clinic")).expectNext(7).verifyComplete();

        verify(port).removeTenantRows("north-clinic");
    }

    @Test
    @DisplayName("a tenant with no rows left answers 0: removing twice is harmless")
    void answersZeroWhenNothingIsLeft() {
        when(port.removeTenantRows("beta")).thenReturn(Mono.just(0));

        StepVerifier.create(service.remove("beta")).expectNext(0).verifyComplete();
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "", "Alpha", "a", "x'; DROP TABLE raw.t; --", "has space"})
    @DisplayName("an id that is no slug is FIELD_INVALID and never reaches the port, the all-tenants marker included")
    void noSlugNeverReachesThePort(String id) {
        StepVerifier.create(service.remove(id))
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(AppException.class,
                        a -> assertThat(a.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID)))
                .verify();

        verifyNoInteractions(port);
    }

    @Test
    @DisplayName("a failure of the port passes through unchanged, with one DEBUG line naming its code (GUIDE §7)")
    void portFailurePassesThroughWithItsCode() {
        AppException failure = new AppException(ErrorCode.DATABASE_ERROR);
        when(port.removeTenantRows("north-clinic")).thenReturn(Mono.error(failure));

        List<ILoggingEvent> logged = loggedWhile(() ->
                StepVerifier.create(service.remove("north-clinic")).expectErrorMatches(e -> e == failure).verify());

        assertThat(logged).filteredOn(event -> event.getLevel() == Level.DEBUG)
                .extracting(ILoggingEvent::getFormattedMessage)
                .contains("Removing the data of tenant failed: tenant=north-clinic, error=DATABASE_ERROR");
    }

    @Test
    @DisplayName("a missing id is FIELD_INVALID too")
    void nullIsRefused() {
        StepVerifier.create(service.remove(null)).expectError(AppException.class).verify();

        verifyNoInteractions(port);
    }
}
