package {{root}}.core.idempotency;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@link IdempotencyStore#complete} stores what a replay answers (P44): a result with no type, no id
 * or a status no HTTP response has is a bug in the use case, refused before anything is written.
 */
@DisplayName("IdempotencyStore")
class IdempotencyStoreTest {

    private static final IdempotencyKey KEY = IdempotencyKey.of("user-a", "key-1", "POST", "/api/v1/test/x",
            Map.of(), null);
    private static final UUID ID = UUID.fromString("0190a000-0000-7000-8000-000000000001");

    private final JdbcClient jdbcClient = mock(JdbcClient.class);
    private final IdempotencyStore store = new IdempotencyStore(jdbcClient,
            new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5)));

    @Test
    void completeRefusesANullResult() {
        assertThatThrownBy(() -> store.complete(KEY, null, ID, 201))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("resultType");
        assertThatThrownBy(() -> store.complete(KEY, "Thing", null, 201))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("resultId");
        verifyNoInteractions(jdbcClient);
    }

    @Test
    void completeRefusesAStatusNoResponseHas() {
        assertThatThrownBy(() -> store.complete(KEY, "Thing", ID, 99))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("statusCode");
        assertThatThrownBy(() -> store.complete(KEY, "Thing", ID, 600))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("statusCode");
        verifyNoInteractions(jdbcClient);
    }
}
