package com.elioo.analytics.appointmentsperdoctorday.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RemoveTenantDataUseCase;
import com.elioo.analytics.core.messaging.InvalidEventException;

import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the tenant-removal listener does with a record of {@code platform.tenant.v1} (P52, R19): it acts on
 * {@code removed} and on nothing else. The use case is mocked; the deletes are the integration test's.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TenantRemovedListener")
class TenantRemovedListenerTest {

    @Mock
    private RemoveTenantDataUseCase useCase;

    private TenantRemovedListener listener;

    @BeforeEach
    void listener() {
        listener = new TenantRemovedListener(useCase, JsonMapper.builder().build());
    }

    private static ConsumerRecord<String, String> record(String key, String value) {
        return new ConsumerRecord<>(TenantRemovedListener.TOPIC, 0, 0L, key, value);
    }

    private static String tenant(String id, String status) {
        return "{\"id\": \"" + id + "\", \"name\": \"X\", \"status\": \"" + status + "\", \"plan\": \"standard\","
                + " \"updatedAt\": \"2026-12-08T10:00:00Z\", \"someFieldOfALaterVersion\": 1}";
    }

    @Test
    @DisplayName("removed: the tenant's data is removed")
    void removedRemoves() {
        when(useCase.remove("north-clinic")).thenReturn(Mono.just(3));

        listener.on(record("north-clinic", tenant("north-clinic", "removed")));

        verify(useCase).remove("north-clinic");
    }

    @ParameterizedTest
    @ValueSource(strings = {"provisioning", "active", "suspended", "offboarding", "a-state-of-a-later-version"})
    @DisplayName("every other status is skipped")
    void otherStatusesAreSkipped(String status) {
        listener.on(record("beta", tenant("beta", status)));

        verifyNoInteractions(useCase);
    }

    @Test
    @DisplayName("a record with no value is skipped")
    void tombstoneIsSkipped() {
        listener.on(record("beta", null));

        verifyNoInteractions(useCase);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[1, 2]", "{\"id\": \"beta\"}"})
    @DisplayName("a value that is no tenant record is an invalid event, for the dead letter")
    void unreadableIsInvalid(String value) {
        assertThatThrownBy(() -> listener.on(record("beta", value))).isInstanceOf(InvalidEventException.class);

        verifyNoInteractions(useCase);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "Beta", "x y"})
    @DisplayName("a removed record whose id is no slug is an invalid event: the marker never reaches the use case")
    void badIdIsInvalid(String id) {
        assertThatThrownBy(() -> listener.on(record("beta", tenant(id, "removed"))))
                .isInstanceOf(InvalidEventException.class);

        verify(useCase, never()).remove(anyString());
    }
}
