package com.elioo.appointment.integration.base;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.data.domain.Sort;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * The servlet base layer against real Postgres (GUIDE §9): reads see live rows only, partial
 * updates resolve every key through the mapping and stamp the audit columns, an owned row is
 * reached only with its owner (accepted: P21), and a sort names mapped properties only.
 *
 * <p>The probe tables are this test's own: created before the first test, dropped after the last,
 * and emptied before each test by {@link AbstractIntegrationTest}'s cleanup like any other table.
 */
@DisplayName("Servlet base repository layer against real Postgres")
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

    /** The fragment itself, for the by-id methods the owned API does not expose. */
    @Autowired
    private ProbeRepositoryImpl probes;

    @BeforeAll
    static void createProbeTable(@Autowired JdbcClient jdbcClient) {
        jdbcClient.sql("DROP TABLE IF EXISTS " + TABLE).update();
        jdbcClient.sql("""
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
                """.formatted(TABLE)).update();
        jdbcClient.sql("DROP TABLE IF EXISTS " + PUBLISHED_TABLE).update();
        jdbcClient.sql("""
                CREATE TABLE %s (
                    id          uuid        PRIMARY KEY,
                    owner_id    uuid        NOT NULL,
                    label       text        NOT NULL,
                    recorded_at timestamptz,
                    kind        text        NOT NULL,
                    ref_id      uuid,
                    version     bigint      NOT NULL DEFAULT 1,
                    created_by  text        NOT NULL,
                    created_at  timestamptz NOT NULL,
                    updated_by  text        NOT NULL,
                    updated_at  timestamptz NOT NULL,
                    deleted_at  timestamptz
                )
                """.formatted(PUBLISHED_TABLE)).update();
    }

    @AfterAll
    static void dropProbeTable(@Autowired JdbcClient jdbcClient) {
        jdbcClient.sql("DROP TABLE IF EXISTS " + TABLE).update();
        jdbcClient.sql("DROP TABLE IF EXISTS " + PUBLISHED_TABLE).update();
    }

    @BeforeEach
    void signIn() {
        SecurityContextHolder.getContextHolderStrategy().getContext()
                .setAuthentication(UsernamePasswordAuthenticationToken.authenticated(CALLER, null, List.of()));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.getContextHolderStrategy().clearContext();
    }

    /** A row written past the base layer, by someone else and earlier, so a stamp shows. */
    private UUID inserted(UUID owner, String label, Instant deletedAt) {
        UUID id = Ids.newId();
        jdbcClient.sql("""
                INSERT INTO %s (id, owner_id, label, recorded_at, kind, created_by, created_at, updated_by, updated_at,
                                deleted_at)
                VALUES (:id, :owner, :label, :recordedAt, 'A', :seeder, :earlier, :seeder, :earlier, :deletedAt)
                """.formatted(TABLE))
                .param("id", id)
                .param("owner", owner)
                .param("label", label)
                .param("recordedAt", OffsetDateTime.ofInstant(RECORDED, ZoneOffset.UTC))
                .param("seeder", SEEDER)
                .param("earlier", OffsetDateTime.ofInstant(EARLIER, ZoneOffset.UTC))
                .param("deletedAt", deletedAt == null ? null : OffsetDateTime.ofInstant(deletedAt, ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .update();
        return id;
    }

    private UUID live(UUID owner, String label) {
        return inserted(owner, label, null);
    }

    private UUID deleted(UUID owner, String label) {
        return inserted(owner, label, EARLIER);
    }

    private Stored stored(UUID id) {
        return jdbcClient.sql("""
                SELECT label, recorded_at, created_by, created_at, updated_by, updated_at, deleted_at, kind, ref_id
                FROM %s WHERE id = :id
                """.formatted(TABLE))
                .param("id", id)
                .query((rs, row) -> new Stored(rs.getString("label"),
                        instant(rs.getObject("recorded_at", OffsetDateTime.class)),
                        rs.getString("created_by"), instant(rs.getObject("created_at", OffsetDateTime.class)),
                        rs.getString("updated_by"), instant(rs.getObject("updated_at", OffsetDateTime.class)),
                        instant(rs.getObject("deleted_at", OffsetDateTime.class)),
                        rs.getString("kind"), rs.getObject("ref_id", UUID.class)))
                .single();
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static void assertRefused(Runnable call, ErrorCode code, String details) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(code);
                    assertThat(e.getDetails()).isEqualTo(details);
                });
    }

    private static List<String> labels(List<ProbeEntity> rows) {
        return rows.stream().map(ProbeEntity::getLabel).toList();
    }

    @Nested
    @DisplayName("save")
    class Save {

        @Test
        @DisplayName("fills the four audit columns from the caller and the Clock (decided: D11)")
        void fillsAuditColumnsFromCallerAndClock() {
            UUID id = Ids.newId();

            repository.save(new ProbeEntity(id, OWNER, "a", RECORDED, ProbeEntity.Kind.A, null, null, null, null, null, null));

            assertThat(stored(id)).isEqualTo(new Stored("a", RECORDED, CALLER, NOW, CALLER, NOW, null, "A", null));
        }

        @Test
        @DisplayName("with no caller, the auditor is system")
        void noCallerIsSystem() {
            SecurityContextHolder.getContextHolderStrategy().clearContext();
            UUID id = Ids.newId();

            repository.save(new ProbeEntity(id, OWNER, "a", RECORDED, ProbeEntity.Kind.A, null, null, null, null, null, null));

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

            assertThat(probes.findLiveById(id)).get().extracting(ProbeEntity::getLabel).isEqualTo("a");
        }

        @Test
        @DisplayName("a soft-deleted row is empty")
        void softDeletedRowIsEmpty() {
            UUID id = deleted(OWNER, "a");

            assertThat(probes.findLiveById(id)).isEmpty();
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
            assertThat(probes.countByCriteria(Criteria.empty())).isEqualTo(2);
            assertThat(labels(probes.selectByCriteria(Criteria.where("label").is("c")))).isEmpty();
            assertThat(probes.countByCriteria(Criteria.where("label").is("c"))).isZero();
        }

        @Test
        @DisplayName("an OR in the caller's criteria stays inside the live filter: no soft-deleted row escapes")
        void orStaysInsideTheLiveFilter() {
            live(OWNER, "a");
            deleted(OWNER, "c");
            Criteria either = Criteria.where("label").is("c").or("label").is("a");

            assertThat(labels(probes.selectByCriteria(either))).containsExactly("a");
            assertThat(labels(probes.selectByCriteria(either, PageRequest.of(0, 10, Sort.by("label"))))).containsExactly("a");
            assertThat(probes.countByCriteria(either)).isEqualTo(1);
            assertThat(labels(repository.selectOwnedByCriteria(OWNER, either))).containsExactly("a");
            assertThat(repository.countOwnedByCriteria(OWNER, either)).isEqualTo(1);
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
        @DisplayName("a sort property the entity does not map is FIELD_INVALID naming it, a column name included")
        void unmappedSortIsRefused() {
            live(OWNER, "a");

            assertRefused(() -> probes.selectByCriteria(Criteria.empty(), PageRequest.of(0, 10, Sort.by("nope"))),
                    ErrorCode.FIELD_INVALID, "nope");
            assertRefused(() -> probes.selectByCriteria(Criteria.empty(), PageRequest.of(0, 10, Sort.by("label", "nope"))),
                    ErrorCode.FIELD_INVALID, "nope");
            assertRefused(() -> probes.selectByCriteria(Criteria.empty(), PageRequest.of(0, 10, Sort.by("deleted_at"))),
                    ErrorCode.FIELD_INVALID, "deleted_at");
            assertRefused(() -> probes.selectByCriteria(Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("label; DROP TABLE x"))), ErrorCode.FIELD_INVALID, "label; DROP TABLE x");
            assertRefused(() -> repository.selectOwnedByCriteria(OWNER, Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("nope"))), ErrorCode.FIELD_INVALID, "nope");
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

            assertThat(probes.countAcrossOwnersByCriteria(Criteria.empty())).isEqualTo(2);
        }

        @Test
        @DisplayName("refuse a sort property the entity does not map, a column name included")
        void acrossOwnersRefusesAnUnmappedSort() {
            live(OWNER, "a");

            assertRefused(() -> probes.selectAcrossOwnersByCriteria(Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("deleted_at"))), ErrorCode.FIELD_INVALID, "deleted_at");
        }

        @Test
        @DisplayName("keep an OR in the caller's criteria inside the live filter")
        void acrossOwnersKeepsAnOrInsideTheLiveFilter() {
            live(OWNER, "a");
            deleted(OTHER_OWNER, "c");
            Criteria either = Criteria.where("label").is("a").or("label").is("c");

            assertThat(labels(probes.selectAcrossOwnersByCriteria(either, PageRequest.of(0, 10, Sort.by("label")))))
                    .containsExactly("a");
            assertThat(probes.countAcrossOwnersByCriteria(either)).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("update")
    class Update {

        @Test
        @DisplayName("on recordedAt writes recorded_at and stamps updated_at and updated_by from the Clock and the caller")
        void writesTheColumnAndStampsTheAudit() {
            UUID id = live(OWNER, "a");

            ProbeEntity updated = probes.update(id, Map.of("recordedAt", RECORDED_LATER));

            assertThat(updated.getRecordedAt()).isEqualTo(RECORDED_LATER);
            assertThat(stored(id)).isEqualTo(new Stored("a", RECORDED_LATER, SEEDER, EARLIER, CALLER, NOW, null, "A", null));
        }

        @Test
        @DisplayName("an enum and a UUID are stored as save stores them: the enum's name, the uuid itself")
        void enumAndUuidAreStoredAsSaveStoresThem() {
            UUID ref = Ids.newId();
            UUID saved = Ids.newId();
            repository.save(new ProbeEntity(saved, OWNER, "a", RECORDED, ProbeEntity.Kind.B, ref,
                    null, null, null, null, null));
            UUID updated = live(OWNER, "a");

            ProbeEntity read = probes.update(updated, Map.of("kind", ProbeEntity.Kind.B, "refId", ref));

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

            probes.update(id, Map.of("label", hostile));

            assertThat(stored(id).label()).isEqualTo(hostile);
            assertThat(probes.countByCriteria(Criteria.empty())).as("the table is still there").isEqualTo(1);
        }

        @ParameterizedTest(name = "key {0}")
        @ValueSource(strings = {"id", "createdBy", "createdAt", "updatedBy", "updatedAt", "nope", "recorded_at"})
        @DisplayName("on the id, an audit column or a key the entity does not map is FIELD_INVALID, and the row is unchanged")
        void refusesKeysOutsideTheMapping(String key) {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertRefused(() -> probes.update(id, Map.of(key, "x")), ErrorCode.FIELD_INVALID, key);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("a refused key refuses the whole update: the valid keys beside it are not written")
        void refusedKeyRefusesTheWholeUpdate() {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertThatThrownBy(() -> probes.update(id, Map.of("label", "b", "createdBy", "x")))
                    .isInstanceOf(AppException.class);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("on a soft-deleted row is NOT_FOUND, and the row is unchanged")
        void softDeletedRowIsNotFound() {
            UUID id = deleted(OWNER, "a");
            Stored before = stored(id);

            assertRefused(() -> probes.update(id, Map.of("label", "b")), ErrorCode.NOT_FOUND, "id=" + id);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("on an id with no row is NOT_FOUND")
        void missingRowIsNotFound() {
            UUID id = Ids.newId();

            assertRefused(() -> probes.update(id, Map.of("label", "b")), ErrorCode.NOT_FOUND, "id=" + id);
        }

        @Test
        @DisplayName("that soft-deletes the row returns it, read back past the live filter")
        void softDeleteReturnsTheRow() {
            UUID id = live(OWNER, "a");

            ProbeEntity updated = probes.update(id, Map.of("deletedAt", NOW));

            assertThat(updated.getId()).isEqualTo(id);
            assertThat(updated.getDeletedAt()).isEqualTo(NOW);
            assertThat(updated.getUpdatedBy()).isEqualTo(CALLER);
            assertThat(probes.findLiveById(id)).isEmpty();
        }

        @Test
        @DisplayName("with no keys reads the live row, and a soft-deleted one is NOT_FOUND")
        void emptyUpdateReadsTheLiveRow() {
            UUID id = live(OWNER, "a");
            UUID gone = deleted(OWNER, "b");

            assertThat(probes.update(id, Map.of()).getLabel()).isEqualTo("a");
            assertThat(stored(id).updatedAt()).as("nothing written").isEqualTo(EARLIER);
            assertRefused(() -> probes.update(gone, Map.of()), ErrorCode.NOT_FOUND, "id=" + gone);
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

            assertThat(repository.findLiveByIdAndOwner(id, OWNER)).isPresent();
            assertThat(repository.findLiveByIdAndOwner(id, OTHER_OWNER)).isEmpty();
            assertThat(repository.findLiveByIdAndOwner(gone, OWNER)).isEmpty();
        }

        @Test
        @DisplayName("updateOwned writes the owner's row and stamps it")
        void updateOwnedWritesTheOwnersRow() {
            UUID id = live(OWNER, "a");

            ProbeEntity updated = repository.updateOwned(id, OWNER, Map.of("label", "b"));

            assertThat(updated.getLabel()).isEqualTo("b");
            assertThat(stored(id)).isEqualTo(new Stored("b", RECORDED, SEEDER, EARLIER, CALLER, NOW, null, "A", null));
        }

        @Test
        @DisplayName("updateOwned with another owner's id is NOT_FOUND, and the row is unchanged")
        void updateByAnotherOwnerIsNotFound() {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertRefused(() -> repository.updateOwned(id, OTHER_OWNER, Map.of("label", "b")),
                    ErrorCode.NOT_FOUND, "id=" + id);
            assertRefused(() -> repository.updateOwned(id, OTHER_OWNER, Map.of()), ErrorCode.NOT_FOUND, "id=" + id);

            assertThat(stored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("updateOwned refuses the owner as a key: a row cannot move to another owner")
        void updateCannotMoveTheRow() {
            UUID id = live(OWNER, "a");
            Stored before = stored(id);

            assertRefused(() -> repository.updateOwned(id, OWNER, Map.of("ownerId", OTHER_OWNER)),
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
            assertThat(repository.selectOwnedByCriteria(OWNER, Criteria.where("label").is("shared")))
                    .allSatisfy(row -> assertThat(row.getOwnerId()).isEqualTo(OWNER));
            assertThat(repository.selectOwnedByCriteria(OWNER, Criteria.where("label").is("theirs"))).isEmpty();
            assertThat(repository.selectOwnedByCriteria(OWNER, Criteria.where("ownerId").is(OTHER_OWNER)))
                    .as("a criteria naming the other owner still reads this owner's rows only").isEmpty();
            assertThat(labels(repository.selectOwnedByCriteria(OWNER, Criteria.empty(),
                    PageRequest.of(0, 10, Sort.by("label"))))).containsExactly("mine", "shared");
            assertThat(repository.countOwnedByCriteria(OWNER, Criteria.empty())).isEqualTo(2);
            assertThat(repository.countOwnedByCriteria(OWNER, Criteria.where("label").is("theirs"))).isZero();
        }
    }

    @Nested
    @DisplayName("publish counter (P50)")
    class PublishCounter {

        @Autowired
        private PublishedProbeRepository published;

        /** The fragment itself, for the by-id update the owned API does not expose. */
        @Autowired
        private PublishedProbeRepositoryImpl publishedProbes;

        @Autowired
        private PlatformTransactionManager transactionManager;

        /** One stored published row, read straight from the table. */
        record PublishedStored(String label, long version, String updatedBy, Instant updatedAt, Instant deletedAt) {
        }

        /** A row saved as a slice saves one: the domain's create sets version 1. */
        private UUID saved() {
            UUID id = Ids.newId();
            published.save(new PublishedProbeEntity(id, OWNER, "a", RECORDED, ProbeEntity.Kind.A, null, 1L,
                    null, null, null, null, null));
            return id;
        }

        private PublishedStored publishedStored(UUID id) {
            return jdbcClient.sql("SELECT label, version, updated_by, updated_at, deleted_at FROM %s WHERE id = :id"
                    .formatted(PUBLISHED_TABLE))
                    .param("id", id)
                    .query((rs, row) -> new PublishedStored(rs.getString("label"), rs.getLong("version"),
                            rs.getString("updated_by"), instant(rs.getObject("updated_at", OffsetDateTime.class)),
                            instant(rs.getObject("deleted_at", OffsetDateTime.class))))
                    .single();
        }

        @Test
        @DisplayName("an insert starts the version at 1")
        void insertStartsAtOne() {
            UUID id = saved();

            assertThat(publishedStored(id).version()).isEqualTo(1);
            assertThat(publishedProbes.findLiveById(id)).get().extracting(PublishedProbeEntity::getVersion).isEqualTo(1L);
        }

        @Test
        @DisplayName("update and updateOwned each add 1 in the same statement, and the row read back carries it")
        void updateIncrementsVersion() {
            UUID id = saved();

            PublishedProbeEntity first = publishedProbes.update(id, Map.of("label", "b"));
            PublishedProbeEntity second = published.updateOwned(id, OWNER, Map.of("label", "c"));

            assertThat(first.getVersion()).isEqualTo(2L);
            assertThat(second.getVersion()).isEqualTo(3L);
            assertThat(publishedStored(id)).isEqualTo(new PublishedStored("c", 3, CALLER, NOW, null));
        }

        @Test
        @DisplayName("a soft delete is an update: it adds 1 too")
        void softDeleteIncrementsVersion() {
            UUID id = saved();

            PublishedProbeEntity deleted = publishedProbes.update(id, Map.of("deletedAt", NOW));

            assertThat(deleted.getVersion()).isEqualTo(2L);
            assertThat(publishedStored(id)).isEqualTo(new PublishedStored("a", 2, CALLER, NOW, NOW));
        }

        @Test
        @DisplayName("version is not a field key: FIELD_INVALID naming it, and the row is unchanged")
        void versionIsNotAFieldKey() {
            UUID id = saved();
            PublishedStored before = publishedStored(id);

            assertRefused(() -> publishedProbes.update(id, Map.of("label", "b", "version", 7L)),
                    ErrorCode.FIELD_INVALID, "version");
            assertRefused(() -> published.updateOwned(id, OWNER, Map.of("version", 7L)),
                    ErrorCode.FIELD_INVALID, "version");

            assertThat(publishedStored(id)).isEqualTo(before);
        }

        @Test
        @DisplayName("two updates of one row at once get distinct versions, 2 and 3")
        void concurrentUpdatesGetDistinctVersions() throws Exception {
            UUID id = saved();
            CyclicBarrier together = new CyclicBarrier(2);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<Long> first = executor.submit(() -> updateInItsOwnTransaction(id, "b", together));
                Future<Long> second = executor.submit(() -> updateInItsOwnTransaction(id, "c", together));

                assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(2L, 3L);
                assertThat(publishedStored(id).version()).isEqualTo(3);
            } finally {
                executor.shutdownNow();
            }
        }

        /** Both callers open their transaction, meet at the barrier, then update the same row. */
        private Long updateInItsOwnTransaction(UUID id, String label, CyclicBarrier together) {
            return new TransactionTemplate(transactionManager).execute(status -> {
                try {
                    together.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } catch (BrokenBarrierException | TimeoutException e) {
                    throw new IllegalStateException(e);
                }
                return publishedProbes.update(id, Map.of("label", label)).getVersion();
            });
        }
    }

    @Nested
    @DisplayName("locking reads")
    class LockingReads {

        private static final Duration HELD = Duration.ofMillis(500);

        @Autowired
        private TransactionTemplate transaction;

        @Autowired
        private PlatformTransactionManager transactionManager;

        @Test
        @DisplayName("findByIdForUpdate reads the live row, inside a transaction")
        void findByIdForUpdateReadsTheLiveRow() {
            UUID id = live(OWNER, "a");

            Optional<ProbeEntity> row = lockedById(id);

            assertThat(row).get().extracting(ProbeEntity::getLabel).isEqualTo("a");
        }

        @Test
        @DisplayName("a soft-deleted row is empty")
        void softDeletedRowIsEmpty() {
            UUID id = deleted(OWNER, "a");

            assertThat(lockedById(id)).isEmpty();
            assertThat(lockedOwned(id, OWNER)).isEmpty();
        }

        @Test
        @DisplayName("findOwnedForUpdate needs the owner: another owner's id is empty")
        void findOwnedForUpdateNeedsTheOwner() {
            UUID id = live(OWNER, "a");

            assertThat(lockedOwned(id, OWNER)).isPresent();
            assertThat(lockedOwned(id, OTHER_OWNER)).isEmpty();
        }

        @Test
        @DisplayName("a second writer waits for the first and sees the first writer's value")
        void secondWriterWaitsAndSeesTheFirstWritersValue() throws Exception {
            UUID id = live(OWNER, "before");
            CountDownLatch locked = new CountDownLatch(1);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<?> first = executor.submit(() -> transaction.executeWithoutResult(status -> {
                    repository.findOwnedForUpdate(id, OWNER);
                    repository.updateOwned(id, OWNER, Map.of("label", "after-a"));
                    locked.countDown();
                    pause(HELD);
                }));
                assertThat(locked.await(10, TimeUnit.SECONDS)).as("A holds the lock").isTrue();
                pause(Duration.ofMillis(100));

                Future<Duration> second = executor.submit(() -> {
                    long start = System.nanoTime();
                    ProbeEntity row = lockedOwned(id, OWNER).orElseThrow();
                    Duration waited = Duration.ofNanos(System.nanoTime() - start);
                    assertThat(row.getLabel()).isEqualTo("after-a");
                    return waited;
                });

                first.get(10, TimeUnit.SECONDS);
                assertThat(second.get(10, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(Duration.ofMillis(350));
            } finally {
                executor.shutdownNow();
            }
        }

        @Test
        @DisplayName("outside a transaction both methods are refused, naming the method")
        void outsideATransactionIsRefused() {
            UUID id = live(OWNER, "a");

            assertThatThrownBy(() -> probes.findByIdForUpdate(id)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("findByIdForUpdate needs a transaction: the lock ends with it");
            assertThatThrownBy(() -> repository.findOwnedForUpdate(id, OWNER)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("findOwnedForUpdate needs a transaction: the lock ends with it");
        }

        @Test
        @DisplayName("a transaction context without an actual transaction is refused too")
        void aContextWithoutATransactionIsRefused() {
            UUID id = live(OWNER, "a");
            TransactionTemplate supports = new TransactionTemplate(transactionManager);
            supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);

            assertThatThrownBy(() -> supports.execute(status -> probes.findByIdForUpdate(id)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("findByIdForUpdate needs a transaction: the lock ends with it");
            assertThatThrownBy(() -> supports.execute(status -> repository.findOwnedForUpdate(id, OWNER)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("findOwnedForUpdate needs a transaction: the lock ends with it");
        }

        private Optional<ProbeEntity> lockedById(UUID id) {
            return transaction.execute(status -> probes.findByIdForUpdate(id));
        }

        private Optional<ProbeEntity> lockedOwned(UUID id, UUID owner) {
            return transaction.execute(status -> repository.findOwnedForUpdate(id, owner));
        }

        private static void pause(Duration duration) {
            try {
                Thread.sleep(duration);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * Its own context, with a pool of two: the test takes both connections, so the next read
     * waits the pool's connection timeout and fails, never hangs. Closed after, so the run
     * keeps no extra connections to the one container.
     */
    @Nested
    @DisplayName("with every pool connection taken")
    // With tenancy the pool a connection with no tenant comes from is the platform database's (P51).
    @TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "elioo.tenancy.databases.shared-1.max-pool-size=2",
        "spring.datasource.hikari.connection-timeout=1000"
    })
    @DirtiesContext
    class PoolExhausted {

        @Autowired
        private DataSource dataSource;

        @Autowired
        private ProbeRepositoryImpl pooledProbes;

        @Test
        @DisplayName("findLiveById fails with CannotGetJdbcConnectionException within 2 s")
        void readFailsFast() throws SQLException {
            try (Connection first = dataSource.getConnection(); Connection second = dataSource.getConnection()) {
                long start = System.nanoTime();

                assertThatThrownBy(() -> pooledProbes.findLiveById(Ids.newId()))
                        .isInstanceOf(CannotGetJdbcConnectionException.class);

                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            }
        }
    }
}
