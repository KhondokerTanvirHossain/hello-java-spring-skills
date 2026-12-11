package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.r2dbc.connection.ConnectionHolder;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.integration.security.TestJwts;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.R2dbcException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/**
 * The tenant transaction (P51, R1): the contract's three first statements, the schema and the role they pick, and a
 * pooled connection that never carries a tenant to the next user, a cancelled chain's included. The tenant rides the
 * Reactor context, never the thread. The servlet stack's test of the same name asks the same questions and expects the
 * same answers; the reactive-only ones are the read-only switch, the thread hop and the cancelled chain.
 */
@DisplayName("Tenant transaction")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
@Import({TenantTransactionIntegrationTest.ProbeService.class, TenantTransactionIntegrationTest.ProbeRoute.class})
@TestPropertySource(properties = "elioo.tenancy.databases.shared-1.max-pool-size=2")
class TenantTransactionIntegrationTest extends AbstractTenancyIntegrationTest {

    /** A use case on the probe table: every method a transaction, reads read-only. */
    @TestComponent
    static class ProbeService {

        private final DatabaseClient db;

        ProbeService(DatabaseClient db) {
            this.db = db;
        }

        @Transactional
        public Mono<Void> insert(String label) {
            return db.sql("INSERT INTO tenant_probe (id, label) VALUES (:id, :label)")
                    .bind("id", UUID.randomUUID())
                    .bind("label", label)
                    .then();
        }

        @Transactional(readOnly = true)
        public Mono<List<String>> labels() {
            return db.sql("SELECT label FROM tenant_probe ORDER BY label")
                    .map(row -> row.get("label", String.class))
                    .all()
                    .collectList();
        }

        @Transactional
        public Mono<Map<String, String>> settings() {
            return settingsNow();
        }

        @Transactional(readOnly = true)
        public Mono<Map<String, String>> readOnlySettings() {
            return settingsNow();
        }

        @Transactional(readOnly = true)
        public Mono<Void> insertReadOnly(String label) {
            return insert(label);
        }

        private Mono<Map<String, String>> settingsNow() {
            return db.sql("""
                    SELECT current_setting('search_path') AS search_path, current_user AS role,
                           current_setting('app.tenant') AS tenant""")
                    .map(row -> Map.of("search_path", row.get("search_path", String.class),
                            "role", row.get("role", String.class), "tenant", row.get("tenant", String.class)))
                    .one();
        }
    }

    /** A tenant route that reads through the probe service. */
    @TestComponent
    @RestController
    static class ProbeRoute {

        private final ProbeService probe;

        ProbeRoute(ProbeService probe) {
            this.probe = probe;
        }

        @GetMapping(PROBE_ROUTE)
        Mono<List<String>> probe() {
            return probe.labels();
        }
    }

    private static final String PROBE_ROUTE = "/api/v1/test/kit-a/tenant-transaction-probe";

    @Autowired
    private TenantDirectory directory;
    @Autowired
    private ProbeService probe;
    @Autowired
    private ConnectionFactory connectionFactory;
    @Autowired
    private ReactiveTransactionManager transactions;

    private static <T> Mono<T> as(String tenant, Mono<T> work) {
        return work.contextWrite(TenantContext.with(tenant));
    }

    private Mono<String> currentUser() {
        return databaseClient.sql("SELECT current_user AS role").map(row -> row.get("role", String.class)).one();
    }

    /** The one value {@code sql} answers on {@code connection}, outside the database client. */
    private static Mono<String> value(Connection connection, String sql) {
        return Flux.from(connection.createStatement(sql).execute())
                .flatMap(result -> result.map((row, metadata) -> String.valueOf(row.get(0, String.class))))
                .single();
    }

    private static String sqlState(Throwable failure) {
        Throwable cause = failure;
        while (cause != null && !(cause instanceof R2dbcException)) {
            cause = cause.getCause();
        }
        assertThat(cause).as("an R2dbcException in the cause chain").isNotNull();
        return ((R2dbcException) cause).getSqlState();
    }

    @Test
    @DisplayName("a tenant sees only its own rows")
    void tenantASeesOnlyItsRows() {
        StepVerifier.create(as("alpha", probe.insert("a1")).then(as("beta", probe.insert("b1")))).verifyComplete();

        StepVerifier.create(as("alpha", probe.labels())).expectNext(List.of("a1")).verifyComplete();
        StepVerifier.create(as("beta", probe.labels())).expectNext(List.of("b1")).verifyComplete();
    }

    @Test
    @DisplayName("a query with a tenant but no transaction finds no tenant table: 42P01")
    void queryOutsideTenantTransactionFails() {
        StepVerifier.create(as("alpha", databaseClient.sql("SELECT * FROM tenant_probe").fetch().all().collectList()))
                .expectErrorSatisfies(failure -> assertThat(sqlState(failure)).isEqualTo("42P01"))
                .verify();
    }

    @Test
    @DisplayName("a read-only transaction runs as the _ro role and cannot write")
    void readOnlyTransactionUsesRoRole() {
        StepVerifier.create(as("alpha", probe.readOnlySettings()))
                .assertNext(settings -> assertThat(settings).containsEntry("role", "t_alpha__" + CONTEXT + "_ro"))
                .verifyComplete();

        // Spring hands the definition's read-only flag to the driver, which opens the transaction READ ONLY: Postgres
        // refuses the write for that (25006) before it checks the role's rights (42501). The role's own lack of the
        // right is readOnlyIsKitCodeOnR2dbc's; either way nothing is written.
        StepVerifier.create(as("alpha", probe.insertReadOnly("nope")))
                .expectErrorSatisfies(failure -> assertThat(sqlState(failure)).isEqualTo("25006"))
                .verify();
        StepVerifier.create(as("alpha", probe.labels())).expectNext(List.of()).verifyComplete();
    }

    @Test
    @DisplayName("read-only on R2DBC is the kit's own: a read-only definition runs as the _ro role")
    void readOnlyIsKitCodeOnR2dbc() {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setReadOnly(true);
        TransactionalOperator readOnly = TransactionalOperator.create(transactions, definition);

        Mono<List<Object>> roleAndRight = databaseClient.sql(
                        "SELECT current_user AS role, has_table_privilege('tenant_probe', 'INSERT') AS can_insert")
                .map(row -> List.<Object>of(row.get("role", String.class), row.get("can_insert", Boolean.class)))
                .one();

        // The role is the kit's choice, not the driver's: the _ro role, which holds no right to write.
        StepVerifier.create(as("alpha", readOnly.transactional(roleAndRight)))
                .expectNext(List.of("t_alpha__" + CONTEXT + "_ro", false))
                .verifyComplete();
    }

    @Test
    @DisplayName("the first statements are the contract's three")
    void firstStatementsAreTheContractsThree() {
        StepVerifier.create(as("alpha", probe.settings()))
                .assertNext(settings -> assertThat(settings).containsEntry("search_path", "t_alpha, ref")
                        .containsEntry("role", "t_alpha__" + CONTEXT + "_rw")
                        .containsEntry("tenant", "alpha"))
                .verifyComplete();
    }

    @Test
    @DisplayName("a slug with a dash gets an underscore schema and role, and its own name in app.tenant")
    void slugWithDashUsesUnderscoreSchemaAndDashedTenant() {
        StepVerifier.create(as("north-clinic", probe.settings()))
                .assertNext(settings -> assertThat(settings).containsEntry("search_path", "t_north_clinic, ref")
                        .containsEntry("role", "t_north_clinic__" + CONTEXT + "_rw")
                        .containsEntry("tenant", "north-clinic"))
                .verifyComplete();
    }

    /**
     * A transaction on {@code db} that is cancelled once its first statement has run: the statement runs, the flag is
     * set, and only then is the chain cancelled, so what is under test is always rollback-on-cancel, never a cancel that
     * beat the connection. Completes empty with whether the statement ran.
     */
    private static Mono<Boolean> cancelledAfterFirstStatement(DatabaseClient db, TransactionalOperator operator, String tenant) {
        AtomicBoolean ran = new AtomicBoolean();
        Sinks.Empty<Void> firstStatementDone = Sinks.empty();
        Mono<String> chain = db.sql("SELECT current_user AS role").map(row -> row.get("role", String.class)).one()
                .doOnNext(role -> {
                    ran.set(true);
                    firstStatementDone.tryEmitEmpty();
                })
                .delayElement(Duration.ofSeconds(30));
        return as(tenant, operator.transactional(chain))
                .takeUntilOther(firstStatementDone.asMono())
                .then(Mono.fromSupplier(ran::get));
    }

    /** What the next acquisition from the pool sees: search_path, role, and the tenant setting. */
    private static Mono<List<String>> nextAcquisition(DatabaseClient db) {
        return db.inConnection(connection -> value(connection, "SHOW search_path")
                .zipWith(value(connection, "SELECT current_user"), List::of)
                .zipWith(value(connection, "SELECT coalesce(current_setting('app.tenant', true), '')"),
                        (two, tenant) -> List.of(two.get(0), two.get(1), tenant)));
    }

    /** What one request saw: inside its transaction, then on the same connection once it had committed. */
    private record Seen(String tenant, String roleInside, String rowInside, String pathAfter, String roleAfter) { }

    /** One request: a transaction that reads, then a read on its connection after the commit, before the release. */
    private Mono<Seen> request(TransactionalOperator operator, String tenant) {
        String[] after = new String[2];
        Mono<List<String>> inside = TransactionSynchronizationManager.forCurrentTransaction().flatMap(sync -> {
            Connection connection = ((ConnectionHolder) sync.getResource(connectionFactory)).getConnection();
            sync.registerSynchronization(new TransactionSynchronization() {
                @Override
                public Mono<Void> afterCommit() {
                    return value(connection, "SHOW search_path").doOnNext(path -> after[0] = path)
                            .then(value(connection, "SELECT current_user")).doOnNext(role -> after[1] = role)
                            .then();
                }
            });
            return currentUser().zipWith(databaseClient.sql("SELECT label FROM tenant_probe")
                    .map(row -> row.get("label", String.class)).one(), List::of);
        });
        return as(tenant, operator.transactional(inside))
                .map(read -> new Seen(tenant, read.get(0), read.get(1), after[0], after[1]));
    }

    @Test
    @DisplayName("a pooled connection carries no tenant to the next request")
    void pooledConnectionCarriesNoTenantToNextRequest() {
        as("alpha", probe.insert("a1")).then(as("beta", probe.insert("b1"))).block();
        TransactionalOperator operator = TransactionalOperator.create(transactions);

        // every 8th request is a cancelled chain: its first statement runs, then it is cancelled mid-transaction
        AtomicInteger cancelledAfterStatement = new AtomicInteger();
        List<Seen> seen = Flux.range(0, 64)
                .flatMap(i -> {
                    String tenant = i % 2 == 0 ? "alpha" : "beta";
                    if (i % 8 != 7) {
                        return request(operator, tenant);
                    }
                    return cancelledAfterFirstStatement(databaseClient, operator, tenant)
                            .doOnNext(ran -> {
                                if (ran) {
                                    cancelledAfterStatement.incrementAndGet();
                                }
                            })
                            .then(Mono.<Seen>empty());
                }, 16)
                .collectList()
                .block(Duration.ofSeconds(60));

        assertThat(cancelledAfterStatement).as("cancelled chains whose first statement ran").hasValue(8);
        assertThat(seen).hasSize(56).allSatisfy(one -> {
            assertThat(one.roleInside()).isEqualTo("t_" + one.tenant() + "__" + CONTEXT + "_rw");
            assertThat(one.rowInside()).isEqualTo(one.tenant().equals("alpha") ? "a1" : "b1");
            assertThat(one.pathAfter()).isEqualTo("no_tenant");
            assertThat(one.roleAfter()).isEqualTo(TenancySql.APP_LOGIN);
        });
        // and every later acquisition on the pool, the cancelled chains' connections included, carries no tenant
        List<List<String>> later = Flux.range(0, 16).flatMap(i -> nextAcquisition(databaseClient), 4)
                .collectList().block(Duration.ofSeconds(30));
        assertThat(later).hasSize(16).allSatisfy(one -> assertThat(one).containsExactly("no_tenant", TenancySql.APP_LOGIN, ""));
    }

    @Test
    @DisplayName("the tenant rides the Reactor context: after a thread hop the transaction is still the tenant's")
    void tenantSurvivesThreadHopInsideTransaction() {
        TransactionalOperator operator = TransactionalOperator.create(transactions);
        Thread[] threads = new Thread[2];
        // The second statement runs on another thread, through a transactional entry that joins the first's.
        Mono<List<String>> twoStatements = currentUser()
                .doOnNext(role -> threads[0] = Thread.currentThread())
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(role -> threads[1] = Thread.currentThread())
                .flatMap(first -> operator.transactional(currentUser()).map(second -> List.of(first, second)));

        StepVerifier.create(as("alpha", operator.transactional(twoStatements)))
                .expectNext(List.of("t_alpha__" + CONTEXT + "_rw", "t_alpha__" + CONTEXT + "_rw"))
                .verifyComplete();
        assertThat(threads[1]).isNotSameAs(threads[0]);
    }

    @Test
    @DisplayName("a tenant placed on a database this service does not hold answers 503 TENANT_NOT_READY with Retry-After")
    void unknownAliasIsNotReady() {
        directory.apply("stray", """
                {"id": "stray", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "shared-2", "schema": "t_stray"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(CONTEXT));

        webTestClient.get().uri(PROBE_ROUTE)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "stray", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    @Test
    @DisplayName("changing the tenant inside a transaction is refused, never served from the first tenant's session")
    void tenantChangeInsideTransactionIsRefused() {
        as("beta", probe.insert("b1")).block();
        TransactionalOperator operator = TransactionalOperator.create(transactions);

        StepVerifier.create(as("alpha", operator.transactional(probe.labels().then(as("beta", probe.labels())))))
                .expectError(IllegalTransactionStateException.class)
                .verify();
        // no tenant leaving a tenant transaction either: a chain whose context holds none, on a thread that holds none
        Mono<List<String>> dropped = Mono.defer(probe::labels)
                .subscribeOn(Schedulers.boundedElastic())
                .contextWrite(context -> context.delete(TenantContext.KEY));
        StepVerifier.create(as("alpha", operator.transactional(probe.labels().then(dropped))))
                .expectError(IllegalTransactionStateException.class)
                .verify();
        // nor one appearing in a transaction that has none
        StepVerifier.create(operator.transactional(as("alpha", probe.labels())))
                .expectError(IllegalTransactionStateException.class)
                .verify();
        // the same tenant joins as before
        StepVerifier.create(as("alpha", operator.transactional(probe.labels()))).expectNext(List.of()).verifyComplete();
    }

    /**
     * One pooled connection, so the next acquisition is the connection the cancelled chain held. A context of its own:
     * the beans come from it, not from the enclosing class's.
     */
    @Nested
    @DisplayName("with one pooled connection")
    @TestPropertySource(properties = "elioo.tenancy.databases.shared-1.max-pool-size=1")
    @DirtiesContext
    class OnePooledConnection {

        @Autowired
        private DatabaseClient onePool;
        @Autowired
        private ReactiveTransactionManager onePoolTransactions;

        @Test
        @DisplayName("a cancelled chain leaves no tenant on the connection")
        void cancelledChainLeavesNoTenantOnTheConnection() {
            TransactionalOperator operator = TransactionalOperator.create(onePoolTransactions);
            for (int i = 0; i < 20; i++) {
                // the first statement runs before the cancel, on every iteration
                assertThat(cancelledAfterFirstStatement(onePool, operator, "alpha").block(Duration.ofSeconds(10)))
                        .as("first statement ran before the cancel %d", i).isTrue();

                // the next acquisition: no tenant, no transaction
                List<String> next = nextAcquisition(onePool).block(Duration.ofSeconds(10));

                assertThat(next).as("acquisition after cancel %d", i)
                        .containsExactly("no_tenant", TenancySql.APP_LOGIN, "");
            }
        }
    }
}
