package com.elioo.analytics.appointmentsperdoctorday.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.analytics.appointmentsperdoctorday.application.port.out.TenantDataPersistencePort;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.validation.ErrorCode;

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

    @Test
    @DisplayName("hands the tenant to the port and answers the rows deleted")
    void removesTheTenantsRows() {
        when(port.removeTenantRows("north-clinic")).thenReturn(7);

        assertThat(service.remove("north-clinic")).isEqualTo(7);

        verify(port).removeTenantRows("north-clinic");
    }

    @Test
    @DisplayName("a tenant with no rows left answers 0: removing twice is harmless")
    void answersZeroWhenNothingIsLeft() {
        when(port.removeTenantRows("beta")).thenReturn(0);

        assertThat(service.remove("beta")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "", "Alpha", "a", "x'; DROP TABLE raw.t; --", "has space"})
    @DisplayName("an id that is no slug is FIELD_INVALID and never reaches the port, the all-tenants marker included")
    void noSlugNeverReachesThePort(String id) {
        assertThatThrownBy(() -> service.remove(id)).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));

        verifyNoInteractions(port);
    }

    @Test
    @DisplayName("a missing id is FIELD_INVALID too")
    void nullIsRefused() {
        assertThatThrownBy(() -> service.remove(null)).isInstanceOf(AppException.class);

        verifyNoInteractions(port);
    }
}
