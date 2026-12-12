package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;
import org.springframework.r2dbc.core.RowsFetchSpec;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.AbstractReactiveTransactionManager;
import org.springframework.transaction.reactive.GenericReactiveTransaction;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.appointment.core.config.DatabaseAliases;

import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link IdempotencyStore#complete} stores what a replay answers (P44): a result with no type, no id
 * or a status no HTTP response has is a bug in the use case, refused before anything is written. The
 * store's SQL names the table {@code elioo.idempotency.table} sets (P51), and the purge runs once per database when
 * the service has several (P51, R9). A key the purge deletes between a claim's insert and its read is claimed again.
 */
@DisplayName("IdempotencyStore")
class IdempotencyStoreTest {

    private static final IdempotencyKey KEY = IdempotencyKey.of("user-a", "key-1", "POST", "/api/v1/test/x",
            Map.of(), null);
    /** A key as a request brings it: with the command's fingerprint, which a claim reads. */
    private static final IdempotencyKey RACING_KEY = IdempotencyKey.of("user-a", "key-1", "POST", "/api/v1/test/x",
            Map.of(), new RequestFingerprint(JsonMapper.builder().build())).withCommand("body");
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

    /** A transaction with no database behind it: the claim's statements are the client's, its synchronization real. */
    private static final class NoDatabaseTransactions extends AbstractReactiveTransactionManager {

        @Override
        protected Object doGetTransaction(TransactionSynchronizationManager synchronizationManager) {
            return new Object();
        }

        @Override
        protected Mono<Void> doBegin(TransactionSynchronizationManager synchronizationManager, Object transaction,
                TransactionDefinition definition) {
            return Mono.empty();
        }

        @Override
        protected Mono<Void> doCommit(TransactionSynchronizationManager synchronizationManager,
                GenericReactiveTransaction status) {
            return Mono.empty();
        }

        @Override
        protected Mono<Void> doRollback(TransactionSynchronizationManager synchronizationManager,
                GenericReactiveTransaction status) {
            return Mono.empty();
        }
    }

    /**
     * A client whose insert meets an existing row and whose select then finds none: the purge deleted the expired key
     * between the two statements. The next insert takes the key, or, {@code everyTime}, meets a row again. Returns the
     * insert's rows, to count the inserts.
     */
    @SuppressWarnings("unchecked")
    private static RowsFetchSpec<Object> purgedBetween(DatabaseClient client, boolean everyTime) {
        DatabaseClient.GenericExecuteSpec other = mock(DatabaseClient.GenericExecuteSpec.class);
        DatabaseClient.GenericExecuteSpec insert = mock(DatabaseClient.GenericExecuteSpec.class);
        DatabaseClient.GenericExecuteSpec select = mock(DatabaseClient.GenericExecuteSpec.class);
        RowsFetchSpec<Object> inserted = mock(RowsFetchSpec.class);
        RowsFetchSpec<Object> read = mock(RowsFetchSpec.class);
        when(client.sql(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            return sql.contains("INSERT INTO") ? insert : sql.contains("SELECT fingerprint") ? select : other;
        });
        when(other.then()).thenReturn(Mono.empty());
        when(insert.bind(anyString(), any())).thenReturn(insert);
        when(insert.map(any(Function.class))).thenReturn(inserted);
        when(inserted.all()).thenReturn(Flux.empty(), everyTime ? Flux.empty() : Flux.just("scope"));
        when(select.bind(anyString(), any())).thenReturn(select);
        when(select.map(any(Function.class))).thenReturn(read);
        when(read.one()).thenReturn(Mono.empty());
        return inserted;
    }

    /** {@link IdempotencyStore#claim} in a transaction that rolls back, so the claimed key needs no result. */
    private static Mono<Claim> claimRolledBack(IdempotencyStore store) {
        return TransactionalOperator.create(new NoDatabaseTransactions()).execute(status -> {
            status.setRollbackOnly();
            return store.claim(RACING_KEY);
        }).single();
    }

    @Test
    @DisplayName("a key the purge deletes between the claim's insert and its read is claimed again, not a 500")
    void keyPurgedBetweenInsertAndReadIsClaimedAgain() {
        DatabaseClient client = mock(DatabaseClient.class);
        RowsFetchSpec<Object> inserted = purgedBetween(client, false);
        IdempotencyStore racing = new IdempotencyStore(client, PLATFORM, oneDatabase());

        StepVerifier.create(claimRolledBack(racing))
                .assertNext(claim -> assertThat(claim).isInstanceOf(Claim.Claimed.class))
                .verifyComplete();
        verify(inserted, times(2)).all();
    }

    @Test
    @DisplayName("a key deleted before every read gives up after the bounded attempts")
    void keyPurgedEveryTimeGivesUp() {
        DatabaseClient client = mock(DatabaseClient.class);
        RowsFetchSpec<Object> inserted = purgedBetween(client, true);
        IdempotencyStore racing = new IdempotencyStore(client, PLATFORM, oneDatabase());

        StepVerifier.create(claimRolledBack(racing))
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("deleted before it could be read"))
                .verify();
        verify(inserted, times(IdempotencyStore.CLAIM_ATTEMPTS)).all();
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
