package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;

import com.elioo.appointment.core.config.DatabaseAliases;

import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * {@link IdempotencyStore#complete} stores what a replay answers (P44): a result with no type, no id
 * or a status no HTTP response has is a bug in the use case, refused before anything is written. The
 * store's SQL names the table {@code elioo.idempotency.table} sets (P51), and the purge runs once per database when
 * the service has several (P51, R9).
 */
@DisplayName("IdempotencyStore")
class IdempotencyStoreTest {

    private static final IdempotencyKey KEY = IdempotencyKey.of("user-a", "key-1", "POST", "/api/v1/test/x",
            Map.of(), null);
    private static final UUID ID = UUID.fromString("0190a000-0000-7000-8000-000000000001");

    private static final IdempotencyProperties PLATFORM =
            new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5), "platform.idempotency_key");
    /** The Reactor context key under which {@link TwoDatabases} names the alias its work runs on. */
    private static final String ALIAS = "test.alias";

    private final DatabaseClient databaseClient = mock(DatabaseClient.class);
    private final IdempotencyStore store = new IdempotencyStore(databaseClient,
            new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5), "appointment.idempotency_key"), oneDatabase());

    /** A service without the tenancy layer's databases: no {@link DatabaseAliases} bean. */
    private static ObjectProvider<DatabaseAliases> oneDatabase() {
        return new StaticListableBeanFactory().getBeanProvider(DatabaseAliases.class);
    }

    /**
     * Two databases, as the tenancy layer's {@code TenantDatabases} holds them: {@link #runOn} records each alias it was
     * asked for and names it in the work's Reactor context, as the layer does; {@code failing} names an alias whose work
     * fails.
     */
    private static final class TwoDatabases implements DatabaseAliases {

        private final List<String> asked = new ArrayList<>();
        private final List<String> ranOn = new ArrayList<>();
        private final String failing;

        TwoDatabases(String failing) {
            this.failing = failing;
        }

        @Override
        public List<String> aliases() {
            return List.of("shared-1", "own-1");
        }

        @Override
        public <T> Mono<T> runOn(String alias, Mono<T> work) {
            return Mono.defer(() -> {
                asked.add(alias);
                return alias.equals(failing) ? Mono.<T>error(new IllegalStateException(alias + " is down"))
                        : work.contextWrite(context -> context.put(ALIAS, alias));
            });
        }

        @Override
        public ConnectionFactory unpooled(String alias) {
            throw new UnsupportedOperationException("the purge takes no session of its own");
        }

        ObjectProvider<DatabaseAliases> provider() {
            return new StaticListableBeanFactory(Map.of("tenantDatabases", this)).getBeanProvider(DatabaseAliases.class);
        }
    }

    /** A client whose every purge statement deletes {@code deleted} rows, noting the alias its context names. */
    @SuppressWarnings("unchecked")
    private static DatabaseClient deleting(long deleted, TwoDatabases databases) {
        DatabaseClient client = mock(DatabaseClient.class);
        DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
        FetchSpec<Map<String, Object>> fetch = mock(FetchSpec.class);
        when(client.sql(anyString())).thenReturn(spec);
        when(spec.bind(anyString(), any())).thenReturn(spec);
        when(spec.fetch()).thenReturn(fetch);
        when(fetch.rowsUpdated()).thenAnswer(invocation -> Mono.deferContextual(context -> {
            databases.ranOn.add(context.getOrDefault(ALIAS, "none"));
            return Mono.just(deleted);
        }));
        return client;
    }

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
        IdempotencyStore platform = new IdempotencyStore(client, PLATFORM, oneDatabase());

        StepVerifier.create(platform.purgeExpired()).expectNext(0).verifyComplete();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(client).sql(sql.capture());
        assertThat(sql.getValue()).contains("DELETE FROM platform.idempotency_key").doesNotContain("appointment.");
        assertThat(sql.getValue().split("platform\\.idempotency_key", -1)).as("the table, named twice").hasSize(3);
    }

    @Test
    @DisplayName("with several databases the purge runs once on each, every statement inside it, and adds their counts")
    void purgeRunsOncePerDatabase() {
        TwoDatabases databases = new TwoDatabases(null);
        IdempotencyStore platform = new IdempotencyStore(deleting(3, databases), PLATFORM, databases.provider());

        StepVerifier.create(platform.purgeExpired()).expectNext(6).verifyComplete();
        assertThat(databases.asked).containsExactly("shared-1", "own-1");
        assertThat(databases.ranOn).containsExactly("shared-1", "own-1");
    }

    @Test
    @DisplayName("a database that fails does not keep the others from being purged; its failure is signalled after")
    void aFailingDatabaseDoesNotStopTheOthers() {
        TwoDatabases databases = new TwoDatabases("shared-1");
        IdempotencyStore platform = new IdempotencyStore(deleting(3, databases), PLATFORM, databases.provider());

        StepVerifier.create(platform.purgeExpired())
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(IllegalStateException.class)
                        .hasMessage("shared-1 is down"))
                .verify();
        assertThat(databases.asked).containsExactly("shared-1", "own-1");
        assertThat(databases.ranOn).containsExactly("own-1");
    }
}
