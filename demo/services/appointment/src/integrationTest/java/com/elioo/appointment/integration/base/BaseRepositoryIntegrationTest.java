package com.elioo.appointment.integration.base;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.AbstractIntegrationTest;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The reactive base layer against real Postgres (GUIDE §9): reads see live rows only, even when
 * the caller's criteria holds an OR; partial updates resolve every key through the mapping and
 * stamp the audit columns; an owned row is reached only with its owner (accepted: P21); a sort
 * names mapped properties only; an unpaged pageable reads every live row.
 *
 * <p>Servlet counterpart: the same nested classes and test names, with three differences. Only this
 * test has {@code SelectAndCount.unpagedReadsEveryLiveRow} (F12 was a reactive bug). Only the servlet
 * test has {@code PoolExhausted}, which needs a JDBC pool, and its {@code unmappedSortIsRefused} also
 * sorts {@code selectOwnedByCriteria}.
 *
 * <p>The probe tables are this test's own: created before the first test, dropped after the last,
 * and emptied before each test by {@link AbstractIntegrationTest}'s cleanup like any other table.
 */
@DisplayName("Reactive base repository layer against real Postgres")
@Import(BaseRepositoryIntegrationTest.FixedClock.class)
class BaseRepositoryIntegrationTest extends AbstractIntegrationTest {

    private static final String TABLE = SCHEMA + ".base_probe";
    private static final String PUBLISHED_TABLE = SCHEMA + ".published_probe";
    private static final Instant NOW = Instant.parse("2026-11-21T08:00:00Z");
    private static final Instant EARLIER = Instant.parse("2026-11-20T08:00:00Z");
    private static final Instant RECORDED = Instant.parse("2026-11-19T10:00:00Z");
    private static final Instant RECORDED_LATER = Instant.parse("2026-11-19T11:30:00Z");
    private static final String CALLER = "user-a";
    private static final String SEEDER = "seeder";
    private static final UUID OWNER = UUID.fromString("00000000-0000-7000-8000-00000000000a");
    private static final UUID OTHER_OWNER = UUID.fromString("00000000-0000-7000-8000-00000000000b");

    /** The test's fixed Clock: every stamp the base layer writes is this instant. */
    @TestConfiguration
    static class FixedClock {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    /** One stored row, read straight from the table. */
    record Stored(String label, Instant recordedAt, String createdBy, Instant createdAt,
                  String updatedBy, Instant updatedAt, Instant deletedAt, String kind, UUID refId) {
    }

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
                    recorded_at timestamptz,
                    kind        text        NOT NULL,
                    ref_id      uuid,
                    created_by  text        NOT NULL,
                    created_at  timestamptz NOT NULL,
                    updated_by  text        NOT NULL,
                    updated_at  timestamptz NOT NULL,
                    deleted_at  timestamptz
                )
                """.formatted(TABLE)).then().block();
        client.sql("DROP TABLE IF EXISTS " + PUBLISHED_TABLE).then().block();
        client.sql("""
                CREATE TABLE %s (
                    id          uuid        PRIMARY KEY,
                    owner_id    uuid        NOT NULL,
                    label       text        NOT NULL,
                    version     bigint      NOT NULL DEFAULT 1,
                    created_by  text        NOT NULL,
                    created_at  timestamptz NOT NULL,
                    updated_by  text        NOT NULL,
                    updated_at  timestamptz NOT NULL,
                    deleted_at  timestamptz
                )
                """.formatted(PUBLISHED_TABLE)).then().block();
    }

    @AfterAll
    static void dropProbeTable(@Autowired DatabaseClient client) {
        client.sql("DROP TABLE IF EXISTS " + TABLE).then().block();
        client.sql("DROP TABLE IF EXISTS " + PUBLISHED_TABLE).then().block();
    }

    private UUID insert(UUID owner, String label, Instant deletedAt) {
        UUID id = Ids.newId();
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql("""
                INSERT INTO %s (id, owner_id, label, recorded_at, kind, created_by, created_at, updated_by, updated_at,
                                deleted_at)
                VALUES (:id, :owner, :label, :recordedAt, 'A', :seeder, :earlier, :seeder, :earlier, :deletedAt)
                """.formatted(TABLE))
                .bind("id", id)
                .bind("owner", owner)
                .bind("label", label)
                .bind("recordedAt", RECORDED)
                .bind("seeder", SEEDER)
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

    private Stored stored(UUID id) {
        return databaseClient.sql("""
                SELECT label, recorded_at, created_by, created_at, updated_by, updated_at, deleted_at, kind, ref_id
                FROM %s WHERE id = :id
                """.formatted(TABLE))
                .bind("id", id)
                .map(row -> new Stored(row.get("label", String.class), row.get("recorded_at", Instant.class),
                        row.get("created_by", String.class), row.get("created_at", Instant.class),
                        row.get("updated_by", String.class), row.get("updated_at", Instant.class),
                        row.get("deleted_at", Instant.class), row.get("kind", String.class),
                        row.get("ref_id", UUID.class)))
                .one()
                .block();
    }

    /** The call run as {@link #CALLER}, the way a request's security context reaches the auditor. */
    private static <T> Mono<T> asCaller(Mono<T> call) {
        return call.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(CALLER, null, List.of())));
    }

    private static void assertRefused(Mono<?> call, ErrorCode code, String details) {
        assertThatThrownBy(call::block)
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(code);
                    assertThat(e.getDetails()).isEqualTo(details);
                });
    }

    private static List<String> labels(Flux<ProbeEntity> rows) {
        return rows.map(ProbeEntity::getLabel).collectList().block();
    }

    @Nested
    @DisplayName("save")
    class Save {

        @Test
        @DisplayName("fills the four audit columns from the caller and the Clock (decided: D11)")
        void fillsAuditColumnsFromCallerAndClock() {
            UUID id = Ids.newId();

            asCaller(repository.save(new ProbeEntity(id, OWNER, "a", RECORDED, ProbeEntity.Kind.A, null,
                    null, null, null, null, null))).block();

            assertThat(stored(id)).isEqualTo(new Stored("a", RECORDED, CALLER, NOW, CALLER, NOW, null, "A", null));
        }

        @Test
        @DisplayName("with no caller, the auditor is system")
        void noCallerIsSystem() {
            UUID id = Ids.newId();

            repository.save(new ProbeEntity(id, OWNER, "a", RECORDED, ProbeEntity.Kind.A, null,
                    null, null, null, null, null)).block();

            assertThat(stored(id).createdBy()).isEqualTo("system");
            assertThat(stored(id).updatedBy()).isEqualTo("system");
        }
    }

    @Nested
    @DisplayName("findLiveById")
    class FindLiveById {

        @Test
        @DisplayName("finds a live row")
        void findsLiveRow() {
            UUID id = live(OWNER, "a");

            assertThat(probes.findLiveById(id).block()).extracting(ProbeEntity::getLabel).isEqualTo("a");
        }

        @Test
        @DisplayName("a soft-deleted row is empty")
        void softDeletedRowIsEmpty() {
            UUID id = deleted(OWNER, "a");

            assertThat(probes.findLiveById(id).block()).isNull();
        }
    }

    @Nested
    @DisplayName("selectByCriteria and countByCriteria")
    class SelectAndCount {

        @Test
        @DisplayName("skip soft-deleted rows")
        void skipSoftDeletedRows() {
            live(OWNER, "a");
            live(OWNER, "b");
            deleted(OWNER, "c");

            assertThat(labels(probes.selectByCriteria(Criteria.empty()))).containsExactlyInAnyOrder("a", "b");
            assertThat(probes.countByCriteria(Criteria.empty()).block()).isEqualTo(2);
            assertThat(labels(probes.selectByCriteria(Criteria.where("label").is("c")))).isEmpty();
            assertThat(probes.countByCriteria(Criteria.where("label").is("c")).block()).isZero();
        }

        @Test
        @DisplayName("an OR in the caller's criteria stays inside the live filter: no soft-deleted row escapes")
        void orStaysInsideTheLiveFilter() {
            live(OWNER, "a");
            deleted(OWNER, "c");
            Criteria either = Criteria.where("label").is("c").or("label").is("a");

            assertThat(labels(probes.selectByCriteria(either))).containsExactly("a");
            assertThat(labels(probes.selectByCriteria(either, PageRequest.of(0, 10, Sort.by("label")))))
                    .containsExactly("a");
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

            assertThat(labels(probes.selectByCriteria(Criteria.empty(), Pageable.unpaged())))
                    .containsExactlyInAnyOrder("a", "b");
            assertThat(labels(probes.selectByCriteria(Criteria.empty(),
                    Pageable.unpaged(Sort.by("label").descending())))).containsExactly("b", "a");
        }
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
    @DisplayName("update")
    class Update {

        @Test
        @DisplayName("on recordedAt writes recorded_at and stamps updated_at and updated_by from the Clock and the caller")
        void writesTheColumnAndStampsTheAudit() {
            UUID id = live(OWNER, "a");

            ProbeEntity updated = asCaller(probes.update(id, Map.of("recordedAt", RECORDED_LATER))).block();

            assertThat(updated.getRecordedAt()).isEqualTo(RECORDED_LATER);
            assertThat(stored(id)).isEqualTo(new Stored("a", RECORDED_LATER, SEEDER, EARLIER, CALLER, NOW, null, "A", null));
        }

        @Test
        @DisplayName("an enum and a UUID are stored as save stores them: the enum's name, the uuid itself")
        void enumAndUuidAreStoredAsSaveStoresThem() {
            UUID ref = Ids.newId();
            UUID saved = Ids.newId();
            asCaller(repository.save(new ProbeEntity(saved, OWNER, "a", RECORDED, ProbeEntity.Kind.B, ref,
                    null, null, null, null, null))).block();
            UUID updated = live(OWNER, "a");

            ProbeEntity read = asCaller(probes.update(updated, Map.of("kind", ProbeEntity.Kind.B, "refId", ref))).block();

            assertThat(stored(updated).kind()).isEqualTo("B").isEqualTo(stored(saved).kind());
            assertThat(stored(updated).refId()).isEqualTo(ref).isEqualTo(stored(saved).refId());
            assertThat(read.getKind()).isEqualTo(ProbeEntity.Kind.B);
            assertThat(read.getRefId()).isEqualTo(ref);
        }

        @Test
        @DisplayName("a hostile string value is bound, stored literally, and runs nothing")
        void hostileValueIsStoredLiterally() {
            UUID id = live(OWNER, "a");
            String hostile = "x'; DROP TABLE " + TABLE + "; --";

            asCaller(probes.update(id, Map.of("label", hostile))).block();

            assertThat(stored(id).label()).isEqualTo(hostile);
            assertThat(probes.countByCriteria(Criteria.empty()).block()).as("the table is still there").isEqualTo(1);
        }

        @ParameterizedTest(name = "key {0}")
        @ValueSource(strings = {"id", "createdBy", "createdAt", "updatedBy", "updatedAt", "nope", "recorded_at"})
        @DisplayName("on the id, an audit column or a key the entity does not map is FIELD_INVALID, and the row is unchanged")
        void refusesKeysOutsideTheMapping(String key) {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertRefused(asCaller(probes.update(id, Map.of(key, "x"))), ErrorCode.FIELD_INVALID, key);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("a refused key refuses the whole update: the valid keys beside it are not written")
        void refusedKeyRefusesTheWholeUpdate() {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertThatThrownBy(() -> asCaller(probes.update(id, Map.of("label", "b", "createdBy", "x"))).block())
                    .isInstanceOf(AppException.class);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("on a soft-deleted row is NOT_FOUND, and the row is unchanged")
        void softDeletedRowIsNotFound() {
            UUID id = deleted(OWNER, "a");
            Stored before = stored(id);

            assertRefused(asCaller(probes.update(id, Map.of("label", "b"))), ErrorCode.NOT_FOUND, "id=" + id);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("on an id with no row is NOT_FOUND")
        void missingRowIsNotFound() {
            UUID id = Ids.newId();

            assertRefused(asCaller(probes.update(id, Map.of("label", "b"))), ErrorCode.NOT_FOUND, "id=" + id);
        }

        @Test
        @DisplayName("that soft-deletes the row returns it, read back past the live filter")
        void softDeleteReturnsTheRow() {
            UUID id = live(OWNER, "a");

            ProbeEntity updated = asCaller(probes.update(id, Map.of("deletedAt", NOW))).block();

            assertThat(updated.getId()).isEqualTo(id);
            assertThat(updated.getDeletedAt()).isEqualTo(NOW);
            assertThat(updated.getUpdatedBy()).isEqualTo(CALLER);
            assertThat(probes.findLiveById(id).block()).isNull();
        }

        @Test
        @DisplayName("with no keys reads the live row, and a soft-deleted one is NOT_FOUND")
        void emptyUpdateReadsTheLiveRow() {
            UUID id = live(OWNER, "a");
            UUID gone = deleted(OWNER, "b");

            assertThat(asCaller(probes.update(id, Map.of())).block().getLabel()).isEqualTo("a");
            assertThat(stored(id).updatedAt()).as("nothing written").isEqualTo(EARLIER);
            assertRefused(asCaller(probes.update(gone, Map.of())), ErrorCode.NOT_FOUND, "id=" + gone);
        }
    }

    @Nested
    @DisplayName("owned rows (accepted: P21)")
    class Owned {

        @Test
        @DisplayName("findLiveByIdAndOwner finds the owner's live row; another owner's id reads as empty")
        void findNeedsTheOwner() {
            UUID id = live(OWNER, "a");
            UUID gone = deleted(OWNER, "b");

            assertThat(repository.findLiveByIdAndOwner(id, OWNER).block()).isNotNull();
            assertThat(repository.findLiveByIdAndOwner(id, OTHER_OWNER).block()).isNull();
            assertThat(repository.findLiveByIdAndOwner(gone, OWNER).block()).isNull();
        }

        @Test
        @DisplayName("updateOwned writes the owner's row and stamps it")
        void updateOwnedWritesTheOwnersRow() {
            UUID id = live(OWNER, "a");

            ProbeEntity updated = asCaller(repository.updateOwned(id, OWNER, Map.of("label", "b"))).block();

            assertThat(updated.getLabel()).isEqualTo("b");
            assertThat(stored(id)).isEqualTo(new Stored("b", RECORDED, SEEDER, EARLIER, CALLER, NOW, null, "A", null));
        }

        @Test
        @DisplayName("updateOwned with another owner's id is NOT_FOUND, and the row is unchanged")
        void updateByAnotherOwnerIsNotFound() {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertRefused(asCaller(repository.updateOwned(id, OTHER_OWNER, Map.of("label", "b"))),
                    ErrorCode.NOT_FOUND, "id=" + id);
            assertRefused(asCaller(repository.updateOwned(id, OTHER_OWNER, Map.of())), ErrorCode.NOT_FOUND, "id=" + id);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("updateOwned refuses the owner as a key: a row cannot move to another owner")
        void updateCannotMoveTheRow() {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertRefused(asCaller(repository.updateOwned(id, OWNER, Map.of("ownerId", OTHER_OWNER))),
                    ErrorCode.FIELD_INVALID, "ownerId");

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("selectOwnedByCriteria and countOwnedByCriteria never return another owner's row")
        void selectNeverReturnsAnotherOwnersRow() {
            live(OWNER, "shared");
            live(OWNER, "mine");
            deleted(OWNER, "gone");
            live(OTHER_OWNER, "shared");
            live(OTHER_OWNER, "theirs");

            assertThat(labels(repository.selectOwnedByCriteria(OWNER, Criteria.empty())))
                    .containsExactlyInAnyOrder("shared", "mine");
            assertThat(labels(repository.selectOwnedByCriteria(OWNER, Criteria.where("label").is("shared"))))
                    .containsExactly("shared");
            assertThat(repository.selectOwnedByCriteria(OWNER, Criteria.where("label").is("shared")).collectList().block())
                    .allSatisfy(row -> assertThat(row.getOwnerId()).isEqualTo(OWNER));
            assertThat(labels(repository.selectOwnedByCriteria(OWNER, Criteria.where("label").is("theirs")))).isEmpty();
            assertThat(labels(repository.selectOwnedByCriteria(OWNER, Criteria.where("ownerId").is(OTHER_OWNER))))
                    .as("a criteria naming the other owner still reads this owner's rows only").isEmpty();
            assertThat(labels(repository.selectOwnedByCriteria(OWNER, Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("label"))))).containsExactly("mine", "shared");
            assertThat(repository.countOwnedByCriteria(OWNER, Criteria.empty()).block()).isEqualTo(2);
            assertThat(repository.countOwnedByCriteria(OWNER, Criteria.where("label").is("theirs")).block()).isZero();
        }
    }

    @Nested
    @DisplayName("publish counter (P50)")
    class PublishCounter {

        private static final Instant DELETED_AT = Instant.parse("2026-11-21T08:00:00Z");

        @Autowired
        private PublishedProbeRepository published;

        /** The fragment itself, for the by-id update the owned API does not expose. */
        @Autowired
        private PublishedProbeRepositoryImpl publishedProbes;

        @Autowired
        private TransactionalOperator transaction;

        /** One stored published row, read straight from the table. */
        record PublishedStored(String label, long version, Instant updatedAt, Instant deletedAt) {
        }

        /** A row saved as a slice saves one: the domain's create sets version 1. */
        private UUID saved() {
            UUID id = Ids.newId();
            published.save(new PublishedProbeEntity(id, OWNER, "a", 1L, null, null, null, null, null)).block();
            return id;
        }

        private PublishedStored publishedStored(UUID id) {
            return databaseClient.sql("SELECT label, version, updated_at, deleted_at FROM %s WHERE id = :id"
                    .formatted(PUBLISHED_TABLE))
                    .bind("id", id)
                    .map(row -> new PublishedStored(row.get("label", String.class), row.get("version", Long.class),
                            row.get("updated_at", Instant.class), row.get("deleted_at", Instant.class)))
                    .one()
                    .block();
        }

        @Test
        @DisplayName("an insert starts the version at 1")
        void insertStartsAtOne() {
            UUID id = saved();

            assertThat(publishedStored(id).version()).isEqualTo(1);
            assertThat(publishedProbes.findLiveById(id).block()).extracting(PublishedProbeEntity::getVersion).isEqualTo(1L);
        }

        @Test
        @DisplayName("update and updateOwned each add 1 in the same statement, and the row read back carries it")
        void updateIncrementsVersion() {
            UUID id = saved();

            PublishedProbeEntity first = publishedProbes.update(id, Map.of("label", "b")).block();
            PublishedProbeEntity second = published.updateOwned(id, OWNER, Map.of("label", "c")).block();

            assertThat(first.getVersion()).isEqualTo(2L);
            assertThat(second.getVersion()).isEqualTo(3L);
            PublishedStored stored = publishedStored(id);
            assertThat(stored.label()).isEqualTo("c");
            assertThat(stored.version()).isEqualTo(3);
            assertThat(stored.updatedAt()).isEqualTo(second.getUpdatedAt());
        }

        @Test
        @DisplayName("a soft delete is an update: it adds 1 too")
        void softDeleteIncrementsVersion() {
            UUID id = saved();

            PublishedProbeEntity deleted = publishedProbes.update(id, Map.of("deletedAt", DELETED_AT)).block();

            assertThat(deleted.getVersion()).isEqualTo(2L);
            assertThat(deleted.getDeletedAt()).isEqualTo(DELETED_AT);
            assertThat(publishedStored(id).version()).isEqualTo(2);
            assertThat(publishedStored(id).deletedAt()).isEqualTo(DELETED_AT);
        }

        @Test
        @DisplayName("version is not a field key: FIELD_INVALID naming it, and the row is unchanged")
        void versionIsNotAFieldKey() {
            UUID id = saved();
            PublishedStored before = publishedStored(id);

            assertFieldInvalid(publishedProbes.update(id, Map.of("label", "b", "version", 7L)), "version");
            assertFieldInvalid(published.updateOwned(id, OWNER, Map.of("version", 7L)), "version");

            assertThat(publishedStored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("two updates of one row at once get distinct versions, 2 and 3")
        void concurrentUpdatesGetDistinctVersions() {
            UUID id = saved();
            Mono<Long> first = publishedProbes.update(id, Map.of("label", "b"))
                .as(transaction::transactional)
                .map(PublishedProbeEntity::getVersion);
            Mono<Long> second = publishedProbes.update(id, Map.of("label", "c"))
                .as(transaction::transactional)
                .map(PublishedProbeEntity::getVersion);

            List<Long> versions = Mono.zip(first, second).map(pair -> List.of(pair.getT1(), pair.getT2()))
                .block(Duration.ofSeconds(20));

            assertThat(versions).containsExactlyInAnyOrder(2L, 3L);
            assertThat(publishedStored(id).version()).isEqualTo(3);
        }

        private static void assertFieldInvalid(Mono<?> call, String key) {
            assertThatThrownBy(call::block)
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.getDetails()).isEqualTo(key);
                });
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
