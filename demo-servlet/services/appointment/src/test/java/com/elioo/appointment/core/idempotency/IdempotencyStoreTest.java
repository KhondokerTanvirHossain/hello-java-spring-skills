package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.appointment.core.config.DatabaseAliases;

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

    private final JdbcClient jdbcClient = mock(JdbcClient.class);
    private final IdempotencyStore store = new IdempotencyStore(jdbcClient,
            new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5), "appointment.idempotency_key"), oneDatabase());

    /** A service without the tenancy layer's databases: no {@link DatabaseAliases} bean. */
    private static ObjectProvider<DatabaseAliases> oneDatabase() {
        return new StaticListableBeanFactory().getBeanProvider(DatabaseAliases.class);
    }

    /**
     * Two databases, as the tenancy layer's {@code TenantDatabases} holds them: {@link #runOn} records each alias it was
     * asked for and which alias the work's statements ran on; {@code failing} names an alias whose work fails.
     */
    private static final class TwoDatabases implements DatabaseAliases {

        private final List<String> asked = new ArrayList<>();
        private final List<String> ranOn = new ArrayList<>();
        private final String failing;
        private String current;

        TwoDatabases(String failing) {
            this.failing = failing;
        }

        @Override
        public List<String> aliases() {
            return List.of("shared-1", "own-1");
        }

        @Override
        public <T> T runOn(String alias, Supplier<T> work) {
            asked.add(alias);
            if (alias.equals(failing)) {
                throw new IllegalStateException(alias + " is down");
            }
            current = alias;
            try {
                return work.get();
            } finally {
                current = null;
            }
        }

        @Override
        public DataSource unpooled(String alias) {
            throw new UnsupportedOperationException("the purge takes no session of its own");
        }

        ObjectProvider<DatabaseAliases> provider() {
            return new StaticListableBeanFactory(Map.of("tenantDatabases", this)).getBeanProvider(DatabaseAliases.class);
        }
    }

    /** A client whose every purge statement deletes {@code deleted} rows, noting the alias it ran on. */
    private static JdbcClient deleting(int deleted, TwoDatabases databases) {
        JdbcClient client = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        when(client.sql(anyString()).param(anyString(), any()).update()).thenAnswer(invocation -> {
            databases.ranOn.add(databases.current);
            return deleted;
        });
        return client;
    }

    /** A transaction with no database behind it: the claim's statements are the client's, its synchronization real. */
    private static final class NoDatabaseTransactions extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    /**
     * A client whose insert meets an existing row and whose select then finds none: the purge deleted the expired key
     * between the two statements. The next insert takes the key, or, {@code everyTime}, meets a row again. Returns the
     * insert's result, to count the inserts.
     */
    @SuppressWarnings("unchecked")
    private static JdbcClient.MappedQuerySpec<String> purgedBetween(JdbcClient client, boolean everyTime) {
        JdbcClient.StatementSpec other = mock(JdbcClient.StatementSpec.class);
        JdbcClient.StatementSpec insert = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        JdbcClient.StatementSpec select = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        JdbcClient.MappedQuerySpec<String> inserted = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.MappedQuerySpec<Object> read = mock(JdbcClient.MappedQuerySpec.class);
        when(client.sql(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            return sql.contains("INSERT INTO") ? insert : sql.contains("SELECT fingerprint") ? select : other;
        });
        when(insert.query(String.class)).thenReturn(inserted);
        when(inserted.list()).thenReturn(List.of(), everyTime ? List.of() : List.of("scope"));
        when(select.query(any(RowMapper.class))).thenReturn(read);
        when(read.optional()).thenReturn(Optional.empty());
        return inserted;
    }

    /** {@link IdempotencyStore#claim} in a transaction that rolls back, so the claimed key needs no result. */
    private static Claim claimRolledBack(IdempotencyStore store) {
        return new TransactionTemplate(new NoDatabaseTransactions()).execute(status -> {
            status.setRollbackOnly();
            return store.claim(RACING_KEY);
        });
    }

    @Test
    @DisplayName("a key the purge deletes between the claim's insert and its read is claimed again, not a 500")
    void keyPurgedBetweenInsertAndReadIsClaimedAgain() {
        JdbcClient client = mock(JdbcClient.class);
        JdbcClient.MappedQuerySpec<String> inserted = purgedBetween(client, false);
        IdempotencyStore racing = new IdempotencyStore(client, PLATFORM, oneDatabase());

        assertThat(claimRolledBack(racing)).isInstanceOf(Claim.Claimed.class);
        verify(inserted, times(2)).list();
    }

    @Test
    @DisplayName("a key deleted before every read gives up after the bounded attempts")
    void keyPurgedEveryTimeGivesUp() {
        JdbcClient client = mock(JdbcClient.class);
        JdbcClient.MappedQuerySpec<String> inserted = purgedBetween(client, true);
        IdempotencyStore racing = new IdempotencyStore(client, PLATFORM, oneDatabase());

        assertThatThrownBy(() -> claimRolledBack(racing)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("deleted before it could be read");
        verify(inserted, times(IdempotencyStore.CLAIM_ATTEMPTS)).list();
    }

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

    @Test
    void purgeNamesTheConfiguredTable() {
        JdbcClient client = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
        IdempotencyStore platform = new IdempotencyStore(client, PLATFORM, oneDatabase());

        platform.purgeExpired();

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

        assertThat(platform.purgeExpired()).isEqualTo(6);
        assertThat(databases.asked).containsExactly("shared-1", "own-1");
        assertThat(databases.ranOn).containsExactly("shared-1", "own-1");
    }

    @Test
    @DisplayName("a database that fails does not keep the others from being purged; its failure is thrown after")
    void aFailingDatabaseDoesNotStopTheOthers() {
        TwoDatabases databases = new TwoDatabases("shared-1");
        IdempotencyStore platform = new IdempotencyStore(deleting(3, databases), PLATFORM, databases.provider());

        assertThatThrownBy(platform::purgeExpired).isInstanceOf(IllegalStateException.class).hasMessage("shared-1 is down");
        assertThat(databases.asked).containsExactly("shared-1", "own-1");
        assertThat(databases.ranOn).containsExactly("own-1");
    }
}
