package {{root}}.integration.base;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import {{root}}.core.util.Ids;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.integration.AbstractIntegrationTest;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The reactive base layer against real Postgres (GUIDE §9): reads see live rows only, even when
 * the caller's criteria holds an OR; a sort names mapped properties only; an unpaged pageable
 * reads every live row. Servlet counterpart: the same names, the same expectations.
 *
 * <p>The probe table is this test's own: created before the first test, dropped after the last,
 * and emptied before each test by {@link AbstractIntegrationTest}'s cleanup like any other table.
 */
@DisplayName("Reactive base repository layer against real Postgres")
class BaseRepositoryIntegrationTest extends AbstractIntegrationTest {

    private static final String TABLE = SCHEMA + ".base_probe";
    private static final Instant EARLIER = Instant.parse("2026-11-20T08:00:00Z");
    private static final UUID OWNER = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    private static final UUID OTHER_OWNER = UUID.fromString("00000000-0000-7000-8000-00000000000b");

    @Autowired
    private ProbeRepository repository;

    /** The fragment itself, for the by-criteria methods the owned API does not expose. */
    @Autowired
    private ProbeRepositoryImpl probes;

    @BeforeAll
    static void createProbeTable(@Autowired DatabaseClient client) {
        client.sql("DROP TABLE IF EXISTS " + TABLE).then().block();
        client.sql("""
                CREATE TABLE %s (
                    id          uuid        PRIMARY KEY,
                    owner_id    uuid        NOT NULL,
                    label       text        NOT NULL,
                    created_by  text        NOT NULL,
                    created_at  timestamptz NOT NULL,
                    updated_by  text        NOT NULL,
                    updated_at  timestamptz NOT NULL,
                    deleted_at  timestamptz
                )
                """.formatted(TABLE)).then().block();
    }

    @AfterAll
    static void dropProbeTable(@Autowired DatabaseClient client) {
        client.sql("DROP TABLE IF EXISTS " + TABLE).then().block();
    }

    private UUID insert(UUID owner, String label, Instant deletedAt) {
        UUID id = Ids.newId();
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql("""
                INSERT INTO %s (id, owner_id, label, created_by, created_at, updated_by, updated_at, deleted_at)
                VALUES (:id, :owner, :label, 'seeder', :earlier, 'seeder', :earlier, :deletedAt)
                """.formatted(TABLE))
                .bind("id", id)
                .bind("owner", owner)
                .bind("label", label)
                .bind("earlier", EARLIER);
        (deletedAt == null ? spec.bindNull("deletedAt", Instant.class) : spec.bind("deletedAt", deletedAt))
                .then().block();
        return id;
    }

    private UUID live(UUID owner, String label) {
        return insert(owner, label, null);
    }

    private UUID deleted(UUID owner, String label) {
        return insert(owner, label, EARLIER);
    }

    private static List<String> labels(Flux<ProbeEntity> rows) {
        return rows.map(ProbeEntity::getLabel).collectList().block();
    }

    @Test
    @DisplayName("an OR in the caller's criteria stays inside the live filter: no soft-deleted row escapes")
    void orStaysInsideTheLiveFilter() {
        live(OWNER, "a");
        deleted(OWNER, "c");
        Criteria either = Criteria.where("label").is("c").or("label").is("a");

        assertThat(labels(probes.selectByCriteria(either))).containsExactly("a");
        assertThat(labels(probes.selectByCriteria(either, PageRequest.of(0, 10, Sort.by("label"))))).containsExactly("a");
        assertThat(probes.countByCriteria(either).block()).isEqualTo(1);
        assertThat(labels(repository.selectOwnedByCriteria(OWNER, either))).containsExactly("a");
        assertThat(repository.countOwnedByCriteria(OWNER, either).block()).isEqualTo(1);
    }

    @Test
    @DisplayName("a sort property the entity does not map is FIELD_INVALID naming it, a column name included")
    void unmappedSortIsRefused() {
        live(OWNER, "a");

        assertRefused(PageRequest.of(0, 10, Sort.by("nope")), "nope");
        assertRefused(PageRequest.of(0, 10, Sort.by("label", "nope")), "nope");
        assertRefused(PageRequest.of(0, 10, Sort.by("deleted_at")), "deleted_at");
        assertRefused(PageRequest.of(0, 10, Sort.by("label; DROP TABLE x")), "label; DROP TABLE x");
    }

    @Test
    @DisplayName("page and sort live rows by the pageable")
    void pageAndSort() {
        live(OWNER, "c");
        live(OWNER, "a");
        live(OWNER, "b");
        deleted(OWNER, "0");

        assertThat(labels(probes.selectByCriteria(Criteria.empty(), PageRequest.of(0, 2, Sort.by("label")))))
                .containsExactly("a", "b");
        assertThat(labels(probes.selectByCriteria(Criteria.empty(), PageRequest.of(1, 2, Sort.by("label")))))
                .containsExactly("c");
        assertThat(labels(probes.selectByCriteria(Criteria.empty(),
                PageRequest.of(0, 10, Sort.by("label").descending())))).containsExactly("c", "b", "a");
    }

    @Test
    @DisplayName("an unpaged pageable reads every live row, sorted if it carries a sort")
    void unpagedReadsEveryLiveRow() {
        live(OWNER, "b");
        live(OWNER, "a");
        deleted(OWNER, "c");

        assertThat(labels(probes.selectByCriteria(Criteria.empty(), Pageable.unpaged()))).containsExactlyInAnyOrder("a", "b");
        assertThat(labels(probes.selectByCriteria(Criteria.empty(), Pageable.unpaged(Sort.by("label").descending()))))
                .containsExactly("b", "a");
    }

    @Nested
    @DisplayName("reads across owners (accepted: P40)")
    class AcrossOwners {

        @Test
        @DisplayName("read every owner's live rows, sorted, and leave soft-deleted rows out")
        void acrossOwnersReadsEveryOwnersLiveRows() {
            live(OWNER, "a");
            live(OTHER_OWNER, "b");
            deleted(OTHER_OWNER, "c");

            assertThat(labels(probes.selectAcrossOwnersByCriteria(Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("label"))))).containsExactly("a", "b");
        }

        @Test
        @DisplayName("count what the read returns")
        void acrossOwnersCountMatchesTheRead() {
            live(OWNER, "a");
            live(OTHER_OWNER, "b");
            deleted(OTHER_OWNER, "c");

            assertThat(probes.countAcrossOwnersByCriteria(Criteria.empty()).block()).isEqualTo(2);
        }

        @Test
        @DisplayName("refuse a sort property the entity does not map, a column name included")
        void acrossOwnersRefusesAnUnmappedSort() {
            live(OWNER, "a");

            assertThatThrownBy(() -> probes.selectAcrossOwnersByCriteria(Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("deleted_at"))).collectList().block())
                    .isInstanceOfSatisfying(AppException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                        assertThat(e.getDetails()).isEqualTo("deleted_at");
                    });
        }

        @Test
        @DisplayName("keep an OR in the caller's criteria inside the live filter")
        void acrossOwnersKeepsAnOrInsideTheLiveFilter() {
            live(OWNER, "a");
            deleted(OTHER_OWNER, "c");
            Criteria either = Criteria.where("label").is("a").or("label").is("c");

            assertThat(labels(probes.selectAcrossOwnersByCriteria(either, PageRequest.of(0, 10, Sort.by("label")))))
                    .containsExactly("a");
            assertThat(probes.countAcrossOwnersByCriteria(either).block()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("locking reads")
    class LockingReads {

        @Autowired
        private TransactionalOperator transaction;

        @Autowired
        private ReactiveTransactionManager transactionManager;

        @Test
        @DisplayName("findByIdForUpdate reads the live row, inside a transaction")
        void findByIdForUpdateReadsTheLiveRow() {
            UUID id = live(OWNER, "a");

            ProbeEntity row = probes.findByIdForUpdate(id).as(transaction::transactional).block();

            assertThat(row).extracting(ProbeEntity::getLabel).isEqualTo("a");
        }

        @Test
        @DisplayName("a soft-deleted row is empty")
        void softDeletedRowIsEmpty() {
            UUID id = deleted(OWNER, "a");

            assertThat(probes.findByIdForUpdate(id).as(transaction::transactional).block()).isNull();
            assertThat(repository.findOwnedForUpdate(id, OWNER).as(transaction::transactional).block()).isNull();
        }

        @Test
        @DisplayName("findOwnedForUpdate needs the owner: another owner's id is empty")
        void findOwnedForUpdateNeedsTheOwner() {
            UUID id = live(OWNER, "a");

            assertThat(repository.findOwnedForUpdate(id, OWNER).as(transaction::transactional).block()).isNotNull();
            assertThat(repository.findOwnedForUpdate(id, OTHER_OWNER).as(transaction::transactional).block()).isNull();
        }

        @Test
        @DisplayName("a second writer waits for the first and sees the first writer's value")
        void secondWriterWaitsAndSeesTheFirstWritersValue() {
            UUID id = live(OWNER, "before");
            Sinks.Empty<Void> locked = Sinks.empty();
            Mono<Void> first = repository.findOwnedForUpdate(id, OWNER)
                .then(repository.updateOwned(id, OWNER, Map.of("label", "after-a")))
                .doOnNext(row -> locked.tryEmitEmpty())
                .then(Mono.delay(Duration.ofMillis(500)))
                .then()
                .as(transaction::transactional);
            Mono<Duration> second = locked.asMono()
                .then(Mono.delay(Duration.ofMillis(100)))
                .then(Mono.defer(() -> {
                    long start = System.nanoTime();
                    return repository.findOwnedForUpdate(id, OWNER)
                        .as(transaction::transactional)
                        .doOnNext(row -> assertThat(row.getLabel()).isEqualTo("after-a"))
                        .map(row -> Duration.ofNanos(System.nanoTime() - start));
                }));

            Duration waited = Mono.zip(first.thenReturn(true), second).map(pair -> pair.getT2())
                .block(Duration.ofSeconds(20));

            assertThat(waited).isGreaterThanOrEqualTo(Duration.ofMillis(350));
        }

        @Test
        @DisplayName("outside a transaction both methods are refused, naming the method")
        void outsideATransactionIsRefused() {
            UUID id = live(OWNER, "a");

            assertThatThrownBy(() -> probes.findByIdForUpdate(id).block()).isInstanceOf(IllegalStateException.class)
                .hasMessage("findByIdForUpdate needs a transaction: the lock ends with it");
            assertThatThrownBy(() -> repository.findOwnedForUpdate(id, OWNER).block()).isInstanceOf(IllegalStateException.class)
                .hasMessage("findOwnedForUpdate needs a transaction: the lock ends with it");
        }
        @Test
        @DisplayName("a transaction context without an actual transaction is refused too")
        void aContextWithoutATransactionIsRefused() {
            UUID id = live(OWNER, "a");
            TransactionalOperator supports = TransactionalOperator.create(transactionManager,
                new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_SUPPORTS));

            assertThatThrownBy(() -> probes.findByIdForUpdate(id).as(supports::transactional).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("findByIdForUpdate needs a transaction: the lock ends with it");
            assertThatThrownBy(() -> repository.findOwnedForUpdate(id, OWNER).as(supports::transactional).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("findOwnedForUpdate needs a transaction: the lock ends with it");
        }
    }

    private void assertRefused(Pageable pageable, String property) {
        assertThatThrownBy(() -> probes.selectByCriteria(Criteria.empty(), pageable).collectList().block())
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.getDetails()).isEqualTo(property);
                });
    }
}
