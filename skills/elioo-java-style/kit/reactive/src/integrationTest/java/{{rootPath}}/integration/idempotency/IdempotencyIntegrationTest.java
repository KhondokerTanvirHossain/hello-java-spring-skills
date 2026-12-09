package {{root}}.integration.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.web.reactive.function.client.WebClient;

import {{root}}.core.idempotency.IdempotencyKey;
import {{root}}.core.idempotency.IdempotencyProperties;
import {{root}}.core.idempotency.IdempotencyStore;
import {{root}}.core.idempotency.RequestFingerprint;
import {{root}}.core.security.TenantContext;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.TestTenancy;
import {{root}}.integration.security.TestJwts;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency-Key on the reactive stack against real Postgres (P44): a retry replays the first
 * answer and writes nothing, a key sent with another request is refused, a concurrent retry waits
 * for the first and then replays it, a rolled-back or dropped first request frees its key, and
 * expired keys are deleted in batches that skip locked rows. Servlet counterpart: the same names,
 * the same expectations.
 *
 * <p>Runs on the kit alone: {@link IdempotencyProbeRoute} and {@link IdempotencyProbeService} are a
 * slice's idempotent create in miniature, on a probe table this test creates and drops.
 *
 * <p>With tenancy (P51) the same tests run as the default tenant: the keys are the table
 * {@code elioo.idempotency.table} names ({@code platform.idempotency_key}, R9), the probe table is in the
 * default tenant's schema, and every claim runs in that tenant's transaction, under its role and row-level
 * security. The test reads both tables through {@code testData}, which works where the default caller's
 * requests do.
 */
@DisplayName("Idempotency-Key on the reactive stack")
@Import({IdempotencyProbeRoute.class, IdempotencyProbeService.class})
class IdempotencyIntegrationTest extends AbstractIntegrationTest {

    /** The probe table, as {@code testData}'s search path finds it: the service's schema, or the default tenant's. */
    private static final String PROBES = "idem_probe";
    private static final UUID GROUP = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID OTHER_GROUP = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final String BODY_A = "{\"label\":\"a\",\"note\":\"n\"}";
    private static final String KEY = "key-1";
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private IdempotencyProbeService service;

    @Autowired
    private IdempotencyStore store;

    @Autowired
    private RequestFingerprint fingerprints;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private IdempotencyProperties idempotency;

    @LocalServerPort
    private int port;

    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();

    /** One answer: its status and envelope. */
    record Answer(int status, JsonNode body) {

        String id() {
            return body.path("data").path("id").asString();
        }

        String code() {
            return body.path("error").path("code").asString();
        }

        String detail() {
            return body.path("error").path("detail").asString();
        }
    }

    /**
     * Made through the tests' own connection, where the default caller's requests write: with tenancy the default
     * tenant's role writes it, so every role may (a probe table, never a slice's). The autowired parameter loads the
     * Spring context first, so Liquibase has made the schema before this table is created (this class run alone, plain).
     */
    @BeforeAll
    static void createProbeTable(@Autowired DatabaseClient contextLoadedFirst) {
        DatabaseClient testData = testDataClient();
        testData.sql("DROP TABLE IF EXISTS " + PROBES).then().block();
        testData.sql("CREATE TABLE " + PROBES + " (id uuid PRIMARY KEY, group_id uuid, label text)").then().block();
        testData.sql("GRANT ALL ON " + PROBES + " TO PUBLIC").then().block();
    }

    @AfterAll
    static void dropProbeTable() {
        testDataClient().sql("DROP TABLE IF EXISTS " + PROBES).then().block();
    }

    @BeforeEach
    void resetSteering() {
        service.holdNext().set(null);
        service.failNext().set(false);
        service.skipCompleteNext().set(false);
        service.claims().drainPermits();
    }

    @AfterEach
    void stopRequests() {
        requests.shutdownNow();
    }

    private Answer post(String subject, UUID group, String key, String body) {
        var spec = webTestClient.post().uri(IdempotencyProbeRoute.PATH, group)
                .header("Authorization", "Bearer " + TestJwts.token(subject, "KIT-A"))
                .contentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            spec = spec.header(IdempotencyKey.HEADER, key);
        }
        var result = spec.bodyValue(body).exchange().expectBody(String.class).returnResult();
        return new Answer(result.getStatus().value(), JSON.readTree(result.getResponseBody()));
    }

    private Answer post(String key, String body) {
        return post("user-a", GROUP, key, body);
    }

    private Future<Answer> postLater(String key, String body) {
        return requests.submit(() -> post(key, body));
    }

    /** Waits until the first request holds its key, then until {@code gap} after it was sent. */
    private void awaitClaimed(long sentAtNanos, Duration gap) throws InterruptedException {
        assertThat(service.claims().tryAcquire(10, TimeUnit.SECONDS)).as("the first request claimed its key").isTrue();
        long left = gap.toNanos() - (System.nanoTime() - sentAtNanos);
        if (left > 0) {
            TimeUnit.NANOSECONDS.sleep(left);
        }
    }

    private static Answer within(Future<Answer> answer) throws Exception {
        return answer.get(30, TimeUnit.SECONDS);
    }

    /** The idempotency keys' table: {@code elioo.idempotency.table}. */
    private String keys() {
        return idempotency.table();
    }

    private long rows(String table) {
        return testData.sql("SELECT count(*) AS n FROM " + table).map(row -> row.get("n", Long.class)).one().block();
    }

    /** {@code work} in one transaction of the default caller: with tenancy, the default tenant's (P51). */
    private <T> Mono<T> inOneTransaction(Mono<T> work) {
        return work.as(transaction::transactional)
                .contextWrite(TenantContext.with(TestTenancy.defaultTenant().orElse(null)));
    }

    /**
     * Sessions on this database, other than the asking one, that are inside a transaction or running
     * a statement. A held transaction's rows are invisible to everyone else, so 0 rows alone would
     * not prove a rollback; no open transaction and 0 rows does.
     */
    private long openTransactions() {
        return databaseClient.sql("""
                SELECT count(*) AS n FROM pg_stat_activity
                WHERE datname = current_database() AND pid <> pg_backend_pid()
                  AND backend_type = 'client backend' AND state <> 'idle'
                """).map(row -> row.get("n", Long.class)).one().block();
    }

    /** Polls, up to {@code budget}, until no transaction is open and neither table holds a row. */
    private boolean released(Duration budget) throws InterruptedException {
        long deadline = System.nanoTime() + budget.toNanos();
        while (rows(PROBES) != 0 || rows(keys()) != 0 || openTransactions() != 0) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        return true;
    }

    private IdempotencyKey key(String subject) {
        return IdempotencyKey.of(subject, KEY, "POST", IdempotencyProbeRoute.PATH, Map.of("groupId", GROUP.toString()),
                fingerprints).withCommand(new IdempotencyProbeRoute.ProbeCommand("a", "n"));
    }

    private static void assertCreated(Answer answer) {
        assertThat(answer.status()).as("status").isEqualTo(201);
        assertThat(answer.id()).as("data.id").isNotEmpty();
    }

    private static void assertRefused(Answer answer, int status, String code) {
        assertThat(answer.status()).as("status").isEqualTo(status);
        assertThat(answer.code()).as("error.code").isEqualTo(code);
    }

    @Test
    @DisplayName("a retry with the same key and body replays the same id and status")
    void retryReplaysSameIdAndStatus() {
        Answer first = post(KEY, BODY_A);
        Answer retry = post(KEY, BODY_A);

        assertCreated(first);
        assertCreated(retry);
        assertThat(retry.id()).isEqualTo(first.id());
    }

    @Test
    @DisplayName("a retry writes nothing: one probe row, one key row")
    void retryWritesNothing() {
        post(KEY, BODY_A);
        post(KEY, BODY_A);

        assertThat(rows(PROBES)).isEqualTo(1);
        assertThat(rows(keys())).isEqualTo(1);
    }

    @Test
    @DisplayName("the same key with another body is 422 IDEMPOTENCY_KEY_REUSED")
    void differentBodyIs422() {
        assertCreated(post(KEY, BODY_A));

        assertRefused(post(KEY, "{\"label\":\"b\",\"note\":\"n\"}"), 422, "IDEMPOTENCY_KEY_REUSED");
        assertThat(rows(PROBES)).isEqualTo(1);
    }

    @Test
    @DisplayName("the same key and body under another path variable is 422: the path is part of the request")
    void sameBodyOtherPathVariableIs422() {
        assertCreated(post("user-a", GROUP, KEY, BODY_A));

        assertRefused(post("user-a", OTHER_GROUP, KEY, BODY_A), 422, "IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    @DisplayName("the same fields in another order, with extra whitespace, are the same request")
    void bodyFormattingDoesNotMatter() {
        Answer first = post(KEY, BODY_A);
        Answer retry = post(KEY, "{\n  \"note\" :  \"n\",\n\t\"label\" : \"a\"\n}  ");

        assertCreated(retry);
        assertThat(retry.id()).isEqualTo(first.id());
    }

    @Test
    @DisplayName("a retry while the first still runs waits for it, then replays its answer")
    void concurrentRetryWaitsThenReplays() throws Exception {
        service.holdNext().set(Duration.ofSeconds(1));
        long sentAt = System.nanoTime();
        Future<Answer> first = postLater(KEY, BODY_A);
        awaitClaimed(sentAt, Duration.ofMillis(200));

        Answer retry = post(KEY, BODY_A);

        assertCreated(within(first));
        assertCreated(retry);
        assertThat(retry.id()).isEqualTo(within(first).id());
        assertThat(rows(PROBES)).isEqualTo(1);
    }

    @Test
    @DisplayName("a retry while the first runs, when the first rolls back, runs itself: one row")
    void retryAfterFirstRollsBackRunsAgain() throws Exception {
        service.holdNext().set(Duration.ofSeconds(1));
        service.failNext().set(true);
        long sentAt = System.nanoTime();
        Future<Answer> first = postLater(KEY, BODY_A);
        awaitClaimed(sentAt, Duration.ofMillis(200));

        Answer retry = post(KEY, BODY_A);

        assertRefused(within(first), 409, "CONFLICT");
        assertCreated(retry);
        assertThat(rows(PROBES)).isEqualTo(1);
        assertThat(rows(keys())).isEqualTo(1);
    }

    @Test
    @DisplayName("a retry that waits past the 5 s lock timeout is 409 IDEMPOTENCY_IN_PROGRESS, in under 6.5 s")
    void waitOver5sIs409InProgress() throws Exception {
        service.holdNext().set(Duration.ofSeconds(7));
        long sentAt = System.nanoTime();
        Future<Answer> first = postLater(KEY, BODY_A);
        awaitClaimed(sentAt, Duration.ofMillis(200));

        long retrySentAt = System.nanoTime();
        Answer retry = post(KEY, BODY_A);
        Duration waited = Duration.ofNanos(System.nanoTime() - retrySentAt);

        assertRefused(retry, 409, "IDEMPOTENCY_IN_PROGRESS");
        assertThat(waited).isLessThan(Duration.ofMillis(6500));
        assertCreated(within(first));
    }

    @Test
    @DisplayName("a request that rolls back frees its key: the same key and body then run")
    void rollbackFreesTheKey() {
        service.failNext().set(true);

        assertRefused(post(KEY, BODY_A), 409, "CONFLICT");
        assertCreated(post(KEY, BODY_A));
        assertThat(rows(keys())).isEqualTo(1);
    }

    @Test
    @DisplayName("a client that disconnects mid-create rolls its transaction back: the key is free, the retry runs once")
    void cancelledFirstRequestReleasesTheKey() throws Exception {
        service.holdNext().set(Duration.ofSeconds(2));
        long sentAt = System.nanoTime();
        Disposable first = WebClient.create("http://localhost:" + port).post()
                .uri(IdempotencyProbeRoute.PATH, GROUP)
                .header("Authorization", "Bearer " + TestJwts.token("user-a", "KIT-A"))
                .header(IdempotencyKey.HEADER, KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(BODY_A)
                .retrieve()
                .toBodilessEntity()
                .subscribe(answer -> { }, error -> { });
        awaitClaimed(sentAt, Duration.ofMillis(300));
        // At least 100 ms after the claim: past the probe's insert, inside its 2 s hold.
        TimeUnit.MILLISECONDS.sleep(100);

        first.dispose();

        assertThat(released(Duration.ofSeconds(3))).as("within 3 s the dropped request's transaction ended and left no row")
                .isTrue();
        Answer retry = post(KEY, BODY_A);

        assertCreated(retry);
        assertThat(rows(PROBES)).isEqualTo(1);
        assertThat(rows(keys())).isEqualTo(1);
    }

    @Test
    @DisplayName("a use case that claims but never completes fails its transaction: 500, nothing written")
    void claimWithoutCompleteFailsTheTransaction() {
        service.skipCompleteNext().set(true);

        assertRefused(post(KEY, BODY_A), 500, "INTERNAL_ERROR");
        assertThat(rows(PROBES)).isZero();
        assertThat(rows(keys())).isZero();
    }

    @Test
    @DisplayName("keys are scoped per caller: the same key and body from two users are two requests")
    void keysAreScopedPerUser() {
        Answer a = post("user-a", GROUP, KEY, BODY_A);
        Answer b = post("user-b", GROUP, KEY, BODY_A);

        assertCreated(a);
        assertCreated(b);
        assertThat(b.id()).isNotEqualTo(a.id());
        assertThat(rows(keys())).isEqualTo(2);
    }

    @Test
    @DisplayName("no Idempotency-Key is 400 FIELD_REQUIRED naming the header")
    void missingKeyIs400() {
        Answer answer = post(null, BODY_A);

        assertRefused(answer, 400, "FIELD_REQUIRED");
        assertThat(answer.detail()).isEqualTo("Missing header: Idempotency-Key");
        assertThat(rows(PROBES)).isZero();
    }

    static String[] malformedKeys() {
        return new String[] {"", "has space", "a".repeat(256)};
    }

    @ParameterizedTest
    @MethodSource("malformedKeys")
    @DisplayName("an empty key, one with a space, or one of 256 characters is 400 FIELD_INVALID naming the header, never 500")
    void malformedKeyIs400(String key) {
        Answer answer = post(key, BODY_A);

        assertRefused(answer, 400, "FIELD_INVALID");
        assertThat(answer.detail()).isEqualTo("Invalid header: Idempotency-Key");
        assertThat(rows(PROBES)).isZero();
    }

    @Test
    @DisplayName("claim outside a transaction is refused: the key would commit on its own, before the write")
    void claimOutsideATransactionIsRefused() {
        // As the default caller, so with tenancy the tenant is bound: the refusal comes before any statement.
        assertThatThrownBy(() -> store.claim(key("user-a"))
                .contextWrite(TenantContext.with(TestTenancy.defaultTenant().orElse(null))).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("IdempotencyPort.claim needs the use case's transaction");
        assertThat(rows(keys())).isZero();
    }

    @Test
    @DisplayName("complete for a key this transaction did not claim is refused: a stored result is never overwritten")
    void completeWithoutAClaimInThisTransactionIsRefused() {
        Answer first = post(KEY, BODY_A);
        assertCreated(first);
        IdempotencyKey key = key("user-a");
        String refused = "IdempotencyPort.complete needs the key claimed in this transaction: call claim(…) first,"
                + " in the same transaction";

        assertThatThrownBy(() -> inOneTransaction(store.complete(key, "other", UUID.randomUUID(), 200)).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(refused);
        assertThatThrownBy(() -> store.complete(key, "other", UUID.randomUUID(), 200).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(refused);
        assertThat(testData.sql("SELECT result_type, result_id, status_code FROM " + keys())
                .map(row -> row.get("result_type", String.class) + " " + row.get("result_id", UUID.class)
                        + " " + row.get("status_code", Integer.class))
                .one().block())
                .isEqualTo("probe " + first.id() + " 201");
    }

    @Test
    @DisplayName("a second claim of the same key in one transaction is refused, never a replay of nothing")
    void claimTwiceInOneTransactionIsRefused() {
        IdempotencyKey key = key("user-a");

        assertThatThrownBy(() -> inOneTransaction(store.claim(key).then(store.claim(key))).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("IdempotencyPort.claim met this transaction's own key, not yet completed:"
                        + " claim a key once per transaction");
        assertThat(rows(keys())).isZero();
    }

    private void insertKeys(int count, String prefix, String age) {
        testData.sql("""
                INSERT INTO %s (scope, idem_key, fingerprint, result_type, result_id, status_code, created_at)
                SELECT 'user-a', :prefix || g, 'f', 'probe', gen_random_uuid(), 201, now() - CAST(:age AS interval)
                FROM generate_series(1, :count) g
                """.formatted(keys()))
                .bind("prefix", prefix)
                .bind("age", age)
                .bind("count", count)
                .then().block();
    }

    @Test
    @DisplayName("expiry deletes only keys older than the TTL, in batches of 1 000")
    void expiryDeletesOnlyOldKeysInBatches() {
        insertKeys(2500, "old-", "25 hours");
        insertKeys(3, "fresh-", "0 seconds");

        assertThat(store.purgeExpired().block()).isEqualTo(2500);
        assertThat(rows(keys())).isEqualTo(3);
        assertThat(testData.sql("SELECT count(*) AS n FROM " + keys() + " WHERE idem_key LIKE 'fresh-%'")
                .map(row -> row.get("n", Long.class)).one().block()).isEqualTo(3);
    }

    @Test
    @DisplayName("expiry skips a key another transaction holds, without waiting for it")
    void expirySkipsLockedRows() {
        insertKeys(2, "old-", "25 hours");
        Connection holder = Mono.from(connectionFactory.create()).block();
        try {
            Mono.from(holder.beginTransaction()).block();
            assertThat(Flux.from(holder.createStatement("SELECT idem_key FROM " + keys() + " WHERE idem_key = 'old-1' FOR UPDATE")
                            .execute())
                    .flatMap(result -> result.map((row, meta) -> row.get("idem_key", String.class)))
                    .collectList().block())
                    .as("old-1 is locked").containsExactly("old-1");

            long startedAt = System.nanoTime();
            Integer deleted = store.purgeExpired().block();
            Duration took = Duration.ofNanos(System.nanoTime() - startedAt);

            assertThat(took).isLessThan(Duration.ofSeconds(1));
            assertThat(deleted).isEqualTo(1);
            Mono.from(holder.rollbackTransaction()).block();
        } finally {
            Mono.from(holder.close()).block();
        }
        assertThat(testData.sql("SELECT idem_key FROM " + keys()).map(row -> row.get("idem_key", String.class))
                .all().collectList().block()).containsExactly("old-1");
    }
}
