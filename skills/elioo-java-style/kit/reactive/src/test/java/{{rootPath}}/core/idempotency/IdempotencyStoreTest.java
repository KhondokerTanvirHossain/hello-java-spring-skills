package {{root}}.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * {@link IdempotencyStore#complete} stores what a replay answers (P44): a result with no type, no id
 * or a status no HTTP response has is a bug in the use case, refused before anything is written. The
 * store's SQL names the table {@code elioo.idempotency.table} sets (P51).
 */
@DisplayName("IdempotencyStore")
class IdempotencyStoreTest {

    private static final IdempotencyKey KEY = IdempotencyKey.of("user-a", "key-1", "POST", "/api/v1/test/x",
            Map.of(), null);
    private static final UUID ID = UUID.fromString("0190a000-0000-7000-8000-000000000001");

    private final DatabaseClient databaseClient = mock(DatabaseClient.class);
    private final IdempotencyStore store = new IdempotencyStore(databaseClient,
            new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5), "{{schema}}.idempotency_key"));

    @Test
    void completeRefusesANullResult() {
        refused(store.complete(KEY, null, ID, 201), "resultType");
        refused(store.complete(KEY, "Thing", null, 201), "resultId");
        verifyNoInteractions(databaseClient);
    }

    @Test
    void completeRefusesAStatusNoResponseHas() {
        refused(store.complete(KEY, "Thing", ID, 99), "statusCode");
        refused(store.complete(KEY, "Thing", ID, 600), "statusCode");
        verifyNoInteractions(databaseClient);
    }

    private static void refused(Mono<Void> complete, String parameter) {
        StepVerifier.create(complete)
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(parameter))
                .verify();
    }

    @Test
    @SuppressWarnings("unchecked")
    void purgeNamesTheConfiguredTable() {
        DatabaseClient client = mock(DatabaseClient.class);
        DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
        FetchSpec<Map<String, Object>> fetch = mock(FetchSpec.class);
        when(client.sql(anyString())).thenReturn(spec);
        when(spec.bind(anyString(), any())).thenReturn(spec);
        when(spec.fetch()).thenReturn(fetch);
        when(fetch.rowsUpdated()).thenReturn(Mono.just(0L));
        IdempotencyStore platform = new IdempotencyStore(client,
                new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5), "platform.idempotency_key"));

        StepVerifier.create(platform.purgeExpired()).expectNext(0).verifyComplete();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(client).sql(sql.capture());
        assertThat(sql.getValue()).contains("DELETE FROM platform.idempotency_key").doesNotContain("{{schema}}.");
        assertThat(sql.getValue().split("platform\\.idempotency_key", -1)).as("the table, named twice").hasSize(3);
    }
}
