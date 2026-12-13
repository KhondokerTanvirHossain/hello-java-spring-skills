## 9. Persistence

PostgreSQL: R2DBC on the reactive stack, Spring Data JDBC and `JdbcClient` on the servlet stack.
Reads are live-row only, writes go by id, and the database is reached only from
`adapter/out/persistence`. What differs per stack is under `### Reactive` and `### Servlet` at the
end of the section.

### The base layer: what to build on

| Piece | Rule | Why |
|---|---|---|
| `OwnedRepository<E>` + `{Name}Impl extends OwnedRepositoryCustomImpl<E>` | Every entity whose rows belong to someone (`implements OwnedEntity`) | Every read and write names the owner; there is no `findLiveById(id)` or `update(id, …)` to reach another owner's row (accepted: P21) |
| `GenericRepository<E>` + `{Name}Impl extends BaseRepositoryCustomImpl<E>` | Entities with no owner (reference data, the owner table itself) | Reads, counts and paging are scoped to live rows in one place |
| `findLiveByIdAndOwner` / `findOwnedForUpdate` / `selectOwnedByCriteria` / `countOwnedByCriteria` / `selectAcrossOwnersByCriteria` / `countAcrossOwnersByCriteria` (owned); `selectByCriteria` / `countByCriteria` / `findLiveById` / `findByIdForUpdate` (not owned) | Every read the repository's own `@Query` methods do not cover; never `findAll()` or `findById()` | The inherited Spring Data reads skip the `deleted_at` filter |
| `updateOwned(id, ownerId, fields)` / `update(id, fields)` | Partial updates | Every key is resolved through the entity mapping; unknown keys, audit columns and the owner column are rejected; deleted rows are not touched |
| `DynamicCriteriaBuilder` | Filters that come from a request | Takes the endpoint's allow-list of keys; rejects any other key, the owner column included (accepted: P21) |
| A narrow, slice-specific port + hand-written adapter | Always | The port says what the slice does, nothing more |
| `BasePersistenceAdapter` / `BasePersistencePort` | Not in the kit. In an existing repo that has them: only for plain lookup tables | They expose a dozen operations, and their id lookup returned deleted rows |
| `BaseService` / `BaseUseCase` / `BaseController` | Never in a new slice | Business rules hidden in inherited hooks; generic endpoints with no authorisation |
| `updateByFilter` | Never; removed | Filter keys reached the SQL text unchecked, it updated deleted rows, and it was a mass update over HTTP |
| `SafeRepository<E>` (in `shared/db-starter`) | The target that replaces the rows above; built and proven first in a separate project | Unsafe methods are not in its API at all; allow-listed fields; live rows only; audit columns from context; a batch loader against N+1; statement-count tests |

Until `SafeRepository<E>` exists, the kit's `core/base/` is the base layer: the same API on both
stacks, in each stack's types (`### Reactive`, `### Servlet` below).

Read with the lock, `findOwnedForUpdate(id, ownerId)` (or `findByIdForUpdate(id)`), before an update whose
"before" values matter, such as the audit trail's old values (§17). It runs one
`SELECT … FOR UPDATE` on the live row, then reads the row, so a second writer waits and reads the first
writer's values; the lock holds until the transaction ends, and outside a transaction the call is refused.
A writer waiting on a locking read waits without a bound unless its transaction sets `lock_timeout` or a
statement timeout.

The audit columns (`created_by`, `created_at`, `updated_by`, `updated_at`) stay: they show the last change
only, are edited with the row, and record no read. The audit trail, which keeps every change and the reads
a use case marks sensitive, outside the row and for years, is §17.

Deleting is soft: `updateOwned(id, ownerId, Map.of("deletedAt", Instant.now(clock)))` (or `update(id, …)`
for an entity with no owner); both stamp `updated_at` and `updated_by` themselves.

An owned entity on `GenericRepository` would bring back `findLiveById(id)` and `update(id, …)`;
`ArchitectureTest.owned_entities_use_owned_repositories` fails the build when a repository extends
`GenericRepository` for an `OwnedEntity` (violation fixture `owned_entities_use_owned_repositories`).
The owner is the slice's owning id (`patientId`); the fragment names that property and a wrong
name fails at startup.

### Ids

New tables use a Postgres `uuid` primary key holding a **UUIDv7** (decided: D10):
`core/util/Ids.newId()`. Version 7 is time-ordered, so inserts append to the end of the index
and ids sort by creation; the database checks the format; it takes 16 bytes. The domain's
`create(…)` assigns it, so an object has its id from birth. Existing tables keep the id type
they have. An id is not a secret (it reveals its creation time); a `bigint` sequence is not
used: `/patients/1001`, `/patients/1002` invites the record-level attack of §6.

### Entity

`adapter/out/persistence/entity/{{Feature}}Entity.java`:

- `@Table(schema = "health_record", name = "vital_sign")`: snake_case, singular, schema
  always named (without tenancy). Under tenancy (§18) a tenant entity names **no** schema,
  `@Table(name = "vital_sign")`, and is found through the tenant transaction's `search_path`; a
  shared `ref` entity keeps `@Table(schema = "ref", name = …)` (ArchUnit
  `tenant_entities_name_no_schema`, `ref_entities_are_read_only`).
- `implements OwnedEntity` when every row belongs to someone, as a patient's vital sign does
  (P21); `implements BaseEntity` only for a table with no owner. Both are `Persistable<UUID>`
  (`OwnedEntity` extends `BaseEntity`); `isNew()` is `createdAt == null`,
  with **no side effect**: auditing asks it before the insert, so an `isNew()` that minted the
  id would turn the insert into an update.
- `@Column("snake_case")` on every field.
- Audit columns filled by Spring Data auditing (decided: D11): `@CreatedBy` `created_by`,
  `@CreatedDate` `created_at`, `@LastModifiedBy` `updated_by`, `@LastModifiedDate`
  `updated_at`; and `deleted_at` (NULL = live). `core/config/AuditingConfig` takes the
  request's recorded caller (`ref:<value>` under `X-Subject-Ref`, §6, as the log lines and the
  audit trail), else the token's subject (`system` when there is none), and the time from the
  `Clock`. Tested by `SubjectRefIntegrationTest`.
- `@Data @NoArgsConstructor @AllArgsConstructor`; no logic beyond `isNew()`.

```java
@Table(schema = "health_record", name = "vital_sign")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class VitalSignEntity implements OwnedEntity {

    @Id
    private UUID id;

    @Column("patient_id")
    private UUID patientId;

    // … one field per column …

    @CreatedBy        @Column("created_by")  private String createdBy;
    @CreatedDate      @Column("created_at")  private Instant createdAt;
    @LastModifiedBy   @Column("updated_by")  private String updatedBy;
    @LastModifiedDate @Column("updated_at")  private Instant updatedAt;
    @Column("deleted_at")                     private Instant deletedAt;

    @Override
    public boolean isNew() {
        return createdAt == null;
    }
}
```

Auditing covers `save` through a repository. `updateOwned(…)` and `update(id, fields)` go around
Spring Data's auditing, so they stamp the `@LastModifiedDate` and `@LastModifiedBy` columns themselves
from the same `Clock` and caller, and refuses an audit column as a field. A hand-written SQL
insert that skips the columns fails, because they are NOT NULL with no default; a hand-written
SQL update must set `updated_at` and `updated_by` itself. (decided: D11)

### Repository

The slice's repository (`{{Feature}}R2dbcRepository` on the reactive stack, `{{Feature}}JdbcRepository`
on the servlet stack) extends `OwnedRepository<{{Feature}}Entity>`, plus the queries criteria cannot
express. Every hand-written query filters `deleted_at IS NULL`, names the schema (without tenancy;
under tenancy it names none, §18), and takes the owner when it serves a caller. No logging in a repository interface.

Spring Data's `findById`, `findAll` and `deleteById` skip the soft-delete filter, so
`GenericRepository` does not expose them and `ArchitectureTest.no_unfiltered_repository_reads`
fails the build on a call to them outside `core.base` (a repository that still extends
`R2dbcRepository` or `CrudRepository` is caught too). Use `findLiveById` and `selectByCriteria`. (accepted: P14)

The repository, its `{Name}Impl` fragment and a filtered, paged read for each stack are under
`### Reactive` and `### Servlet` below.

### Port and adapter

- The port (`application/port/out/{{Feature}}PersistencePort`) has only the operations
  the slice needs, named for what they do (`create`, `findLiveByPatientIdAndType`), in
  domain types.
- Every read that serves a caller takes the owner and puts it in the query
  (`findLiveByIdAndOwner(id, patientId)`): another owner's id reads as empty, and the
  service answers `*_NOT_FOUND`, never 403, so a record's existence is not revealed.
- The adapter implements it, maps through its `*EntityMapper` (MapStruct writes domain →
  entity; entity → domain is a `default` method calling the domain's `restore(…)`). A constraint
  violation becomes `AppException(ErrorCode.CONFLICT)` ("Constraint violations" below), an
  `AppException` passes through as it is, and every other database error becomes
  `AppException(ErrorCode.DATABASE_ERROR, detail, cause)`, logging ERROR with the exception
  once, here.
- A page is at most 100 rows: a request for more is refused at the door (§6, `PageSizeRule`), and
  the port never returns more than the `Pageable` it was given.
- Logs: DEBUG for reads and writes with ids; ERROR with the exception where it fails; never
  the object.

On the reactive stack (the servlet adapter is under `### Servlet` below):

```java
@Override
public Mono<VitalSign> create(VitalSign vitalSign) {
    return repository.save(mapper.toEntity(vitalSign))
            .map(mapper::toDomain)
            .doOnSuccess(saved -> log.debug("Vital sign persisted: id={}", saved.getId()))
            .onErrorMap(DataIntegrityViolationException.class, e -> refused(vitalSign, e))
            .doOnError(e -> !(e instanceof AppException),
                    e -> log.error("Vital sign insert failed: id={}, patientId={}", vitalSign.getId(), vitalSign.getPatientId(), e))
            .onErrorMap(e -> !(e instanceof AppException),
                    e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save vital sign", e));
}
```

### Mapping (MapStruct)

MapStruct generates the mapping code at compile time (decided: D9). The kit passes
`-Amapstruct.unmappedTargetPolicy=ERROR` and `-Amapstruct.defaultComponentModel=spring`: a
target field nobody maps is a compile error, and each mapper is a bean.

```java
@Mapper
public interface VitalSignEntityMapper {

    VitalSignEntity toEntity(VitalSign vitalSign);

    default VitalSign toDomain(VitalSignEntity entity) {
        return VitalSign.restore(entity.getId(), entity.getPatientId(),
                VitalSignType.valueOf(entity.getType()), entity.getValue(), …);
    }
}

@Mapper
public interface VitalSignResponseMapper {

    @Mapping(target = "unit", expression = "java(vitalSign.getType().unit())")
    VitalSignResponseDto toDto(VitalSign vitalSign);
}
```

- Into the domain: only `create(…)` (new, rule applied) or `restore(…)` (stored). MapStruct
  never fills a domain object.
- `lombok-mapstruct-binding` lets MapStruct see Lombok's getters on entities.
- A mapper test round-trips every field and asserts each one; `equals` would hide a field both
  directions dropped. Kit sample: `build-sample.sh --violation mapstruct_unmapped_target` adds an
  entity column and the build fails with `Unmapped target property`.

### Transactions

`@Transactional` on the application service method whose steps must commit together
(decided: D8). How each stack runs it is under `### Reactive` and `### Servlet` below.

- On the service, never on a controller or an adapter: the use case decides what is one unit.
- **Under tenancy every repository call runs in a transaction**, reads included: only the tenant
  transaction sets the tenant's schema and role, and a call outside one runs in `no_tenant` and fails.
  Every public method of an application service is `@Transactional`, `readOnly = true` for a read
  (ArchUnit `tenant_use_cases_are_transactional`, R12; §18). The plain templates keep their text.
- **The analytics database is the exception** (§19, accepted: P52). Its service opens no tenant
  transaction, even with tenancy: with tenancy, each read or refresh sets `app.tenant` with `set_config(…, true)` as its
  first statement, and row-level security bounds the rows; `*` is the all-tenants marker, set only by kit
  code. It owns no entity and writes only report tables, and deletes a removed tenant's raw and report rows (§19).

### Published entities

An entity whose changes other services copy is **published** (§16). It gets a `version bigint not
null default 1` column and its entity implements the kit's `PublishedEntity`. `version` is a **publish
counter, not optimistic locking** (accepted: P50): there is no expected version to compare, no 409 and
no ETag, and nothing about it is exposed to clients.
- The insert starts it at 1. Every `update(id, fields)` and `updateOwned(id, ownerId, fields)` sets
  `version = version + 1` in the same statement, and `version` is refused as a field key
  (`FIELD_INVALID`). The row lock the update takes serialises concurrent writers of one entity, so
  each gets a distinct, increasing version in commit order.
- The domain object carries `version` (read-only, restored from the row like the audit fields), and
  the persistence port's write methods return the domain object as written, with its new version,
  for the change port (§16).
- A published entity changes only through `update` and `updateOwned`, never by `save` of a row that
  was loaded first: that would write the old in-memory version back. The row read back carries the
  new version only inside the transaction that wrote it, so the write and that read stay in the use
  case's `@Transactional` method.

`outbox_event` (the events a service sends) and `*_view` (a copy of another service's entity) are
stated exceptions to the table rules (§10); both are described in §16.

### Constraint violations

A write the database refuses by a constraint is a conflict, not a fault (accepted: P17): the
adapter maps `DataIntegrityViolationException` to `AppException(ErrorCode.CONFLICT)` (409) and
logs WARN with the constraint's name and ids only. On the reactive stack (the servlet form is under
`### Servlet` below):

```java
.onErrorMap(DataIntegrityViolationException.class, e -> refused(vitalSign, e))

private AppException refused(VitalSign vitalSign, DataIntegrityViolationException e) {
    log.warn("Vital sign insert refused: constraint={}, id={}, patientId={}",
            ErrorCodes.constraintName(e), vitalSign.getId(), vitalSign.getPatientId());
    return new AppException(ErrorCode.CONFLICT);
}
```

The driver's exception is dropped, not wrapped: PostgreSQL's message carries the row's values
(`Key (mobile)=(01700000001)`). `ErrorCodes.constraintName` reads only the name.

### Idempotency: the claim inside the transaction

A marked endpoint's use case (§6) makes the key part of its own transaction, so either the write
and the key both commit or neither does (accepted: P44):

1. **Claim first.** `IdempotencyPort.claim(key)` is the first call inside the `@Transactional`
   method, before the owner lookup and before any write. The kit inserts the key into
   `idempotency_key` in that transaction with `INSERT … ON CONFLICT DO NOTHING`, which never
   raises a unique violation, so the transaction stays usable and the constraint mapping above
   never sees the claim. The answer is a `Claim`:
   - `Claimed`: the key was free; the use case does its work. A key the purge deleted after the
     insert met it and before its read is free too: the kit inserts again (`IdempotencyStoreTest`).
   - `Replay`: the same request already committed; the use case replays it (3.).
   - The same key with another request (another fingerprint) is 422 `IDEMPOTENCY_KEY_REUSED`.
2. **Complete last.** After the write, `complete(key, resultType, resultId, statusCode)` records
   what the request produced (the template: `complete(key, RESULT_TYPE, saved.id(), 201)`, its
   `RESULT_TYPE` the slice's name), and it commits with the write and with the outbox and audit
   rows.
3. **The replay.** On `Replay`, the use case reads the resource by its stored id through the same
   owner-scoped read every other read uses (`findLiveByIdAnd{{Owner}}Id`), maps it and answers it
   with the stored status. It writes nothing: no outbox event, no audit record, no `updated_at`.
   The record is answered as it is now: its body may have changed since, its id has not. A record
   deleted since answers 404, like any read of it. The service logs INFO
   `… create replayed: id=…`.
4. **The before-commit check.** Claim and complete are one unit: a transaction that claimed a key
   and did not complete it fails before commit with an `IllegalStateException` (500
   `INTERNAL_ERROR`, a bug) and rolls back. A marked use case completes or throws; a refusal is an
   `AppException`, which rolls the claim back with everything else, so only committed results are
   remembered and the retry of a refused request runs again. The kit also refuses a claim outside
   an actual transaction, a `complete` for a key this transaction did not claim or with no result
   type, no result id or a status outside 100–599, and a second claim of one key in one
   transaction.
5. **The 5 s wait.** A key another transaction still holds (the first attempt, still running) is
   waited for: if that one commits, this one replays; if it rolls back, this one owns the claim.
   The claim alone runs with `lock_timeout` `'5s'` (reset right after it, so later locks keep
   their own timeout); past it, Postgres's `55P03` is 409 `IDEMPOTENCY_IN_PROGRESS`, never
   `DATABASE_ERROR`. The wait holds one pooled connection for up to 5 s: the pool rule below sizes
   pools with that in mind.
6. **Expiry.** A key is kept for `elioo.idempotency.ttl` (`24h` by default). A kit job deletes
   older keys every `elioo.idempotency.cleanup-interval`, in batches of 1 000 chosen with
   `FOR UPDATE SKIP LOCKED`, so replicas running it at once never wait on each other.

**The `idempotency_key` exception.** The table is the kit's: its changeset ships with the kit, in
the service's schema, and only the kit's `core/idempotency/` touches it: ArchUnit proves no class
outside it depends on `IdempotencyStore` (`ArchitectureTest.idempotency_store_is_the_kits`); a
query on the table written elsewhere is not caught, so never write one. It is a stated exception to the table rules
(§10): a composite primary key `(scope, idem_key)` instead of a UUIDv7 id, no audit columns and no
`deleted_at`; rows are deleted on expiry.

**Under tenancy** (§18) the kit's tables live in the `platform` schema of each database, one set for
every tenant there: `platform.idempotency_key` and `platform.outbox_event` (§16). The key is
`(tenant_id, scope, idem_key)`; `tenant_id` is filled from the transaction's `app.tenant` (no statement
names it) and row-level security shows a tenant transaction its own keys only, so a key never replays
across tenants. The scope of a caller with a tenant is `<tenantId>/<userId>`, which keeps keys apart
where the table names no tenant (`isolation=rls`). The purge runs once per database, as the app login.

The templates pin the order (`claimsBeforeAnyWriteAndCompletesLast`), the replay
(`replayReadsTheStoredIdAndWritesNothing`, `replayOfDeletedResourceIs404`), the refusal that is
never remembered (`refusedCreateIsNeverCompleted`, `retryAfterRefusalRunsAgain`), the 422 and the
scope per user. The kit's `IdempotencyIntegrationTest`, on each stack, proves the rest: the same
body under another path variable, a concurrent retry that waits then replays, a retry after the
first rolls back, the 409 after 5 s, a rollback that frees the key, and a claim without
`complete` that fails its transaction.

### N+1

Never call a repository once per row of a list: not inside a `flatMap` over the rows (reactive),
not in a loop or a `stream().map(…)` over them (servlet). Collect the ids and read once with
`selectByCriteria(Criteria.where("patientId").in(ids))`, then join in memory.

### Outbound HTTP adapters

`adapter/out/api/{{Remote}}ClientAdapter` implements a `*ClientPort`. `client/` holds the
`WebClient` calls (`RestClient` on the servlet stack), `dto/` the wire shapes with `toDomain()`.
Every outbound call has a timeout and a circuit breaker; a failure is logged ERROR with the
exception here and mapped to `AppException(DOWNSTREAM_UNAVAILABLE, detail, cause)`. On the
reactive stack:

```java
return client.readings(patientId, since)
        .timeout(TIMEOUT)
        .transformDeferred(CircuitBreakerOperator.of(deviceHubCircuitBreaker))
        .map(DeviceReadingDto::toDomain)
        .doOnComplete(() -> log.debug("Device readings fetched: patientId={}", patientId))
        .doOnError(e -> log.error("Device hub call failed: patientId={}", patientId, e))
        .onErrorMap(e -> new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Device hub unavailable", e));
```

Templates: `templates/<stack>/main/adapter/out/persistence/…`, `templates/common/main/adapter/out/persistence/…`, `templates/<stack>/main/adapter/out/api/{{Remote}}ClientAdapter.java`.
Kit: `kit/common/src/main/java/{{rootPath}}/core/base/`, `kit/reactive/src/main/java/{{rootPath}}/core/base/`, `kit/servlet/src/main/java/{{rootPath}}/core/base/`.

### Caching and read models

Data many services need (a user's profile, a catalogue entry) belongs to one service and is read by
the others on most requests. Calling the owner every time ties each reader's latency and uptime to
it. One rule picks what a reader does instead (accepted: P45):

- **The service consumes events for that data: a read model.** It keeps its own table of only the
  fields it uses, applied from the owner's change events (messaging, the other half of P45; §16).
- **It does not: a cached client.** A small in-process cache in front of the outbound call, below.
- **It must never be stale** (a permission just revoked, a balance): neither; call every time.

**Where the cache lives.** Inside the outbound adapter (`adapter/out/api/{{Remote}}ClientAdapter`),
around its circuit-breaker call. The port and the application layer do not know a cache exists.
The kit's `core/cache/` makes one per remote, a Caffeine cache: `CachedLookups.create("<remote>")`
returns a `CachedLookup` on the servlet stack, `ReactiveCachedLookups.create("<remote>")` a
`ReactiveCachedLookup` on the reactive one. The template's adapter shows, in a comment, how to add
one; there is no cache until you do. The comment at a real cache says what it caches and why it may
be that stale.

**Three properties** per cache, `elioo.cache.<name>.*`, the name in kebab-case:

| Property | Default | What it does |
|---|---|---|
| `max-size` | none: required | the most entries the cache holds |
| `expire-after-write` | none: required (`5m` in the template) | how long a value is fresh |
| `serve-stale-for` | `1h` | how long after that a value may still answer a transient failure |

```properties
elioo.cache.<remote>.max-size=10000
elioo.cache.<remote>.expire-after-write=5m
```

A cache without `max-size` or `expire-after-write` (or with one blank) refuses the service's start:
`Cache setting missing: elioo.cache.<name>.<property> (GUIDE §9: every cache declares its size and expiry)`.
A value present but malformed (`10k`, `5 minutes`), a size below 1, an expiry of zero or a negative
duration refuses it too, as `Cache setting invalid: elioo.cache.<name>.<property> (…)`.

**Stale on error.** A value older than `expire-after-write` is loaded again. When that call fails
transiently (the remote unreachable or too slow, a 5xx, its circuit open) and the old value is
younger than `expire-after-write` plus `serve-stale-for`, the old value answers and
`cache.stale.served` (tag `cache=<name>`) counts it. Any other failure, or a value past that
window, goes on to the adapter's usual `DOWNSTREAM_UNAVAILABLE`.

**Never cached:** errors, a 404 or any other not-found, empty results. Any failure that is not
transient (a 4xx such as 400, 401, 403, 404 or 429, an answer that cannot be decoded) also forgets
the value from before it, and so does an empty result, so a later outage never brings back what the
remote said is gone or refused. Metrics per cache, tagged `cache=<name>`: Micrometer's Caffeine binder (`cache.gets` by
`result`, a hit being a fresh value; `cache.size`; `cache.evictions`) and `cache.stale.served`.

**Personal data** may be cached in memory only, with a short expiry; it is never written to a
shared store. **No service reads another service's Redis or database**: a store two services read
is a shared schema. A Redis cache, where one is ever needed, is private to the service that owns
it.

Kit: `kit/common/src/main/java/{{rootPath}}/core/cache/` (`CacheSettings`, `CacheEntry`),
`kit/<stack>/src/main/java/{{rootPath}}/core/cache/`.

### Reactive

#### The base layer

```java
// core/base/OwnedRepository.java: every read and write with its owner (accepted: P21)
@NoRepositoryBean
public interface OwnedRepository<T extends OwnedEntity>
        extends Repository<T, UUID>, OwnedRepositoryCustom<T> {

    <S extends T> Mono<S> save(S entity);
}

// core/base/OwnedRepositoryCustom.java
public interface OwnedRepositoryCustom<T extends OwnedEntity> {
    Mono<T> findLiveByIdAndOwner(UUID id, UUID ownerId);
    Mono<T> findOwnedForUpdate(UUID id, UUID ownerId);   // SELECT … FOR UPDATE, then the live read; needs a transaction
    Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable);
    Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria);
    Mono<Long> countOwnedByCriteria(UUID ownerId, Criteria criteria);
    Flux<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable);   // accepted: P40
    Mono<Long> countAcrossOwnersByCriteria(Criteria criteria);
    Mono<T> updateOwned(UUID id, UUID ownerId, Map<String, Object> fields);
}

// core/base/GenericRepository.java (entities with no owner): no findById, no findAll, no deleteById
@NoRepositoryBean
public interface GenericRepository<T extends BaseEntity>
        extends Repository<T, UUID>, GenericRepositoryCustom<T> {

    <S extends T> Mono<S> save(S entity);
}

// core/base/GenericRepositoryCustom.java
public interface GenericRepositoryCustom<T> {
    Mono<T> findLiveById(UUID id);
    Mono<T> findByIdForUpdate(UUID id);   // SELECT … FOR UPDATE, then the live read; needs a transaction
    Flux<T> selectByCriteria(Criteria criteria, Pageable pageable);
    Flux<T> selectByCriteria(Criteria criteria);
    Mono<Long> countByCriteria(Criteria criteria);
    Mono<T> update(UUID id, Map<String, Object> fields);
}
```

`GenericRepository` extends the Spring Data marker `Repository`, not `R2dbcRepository`, so
the unsafe inherited reads are not callable at all. In a repo whose `GenericRepository` still
extends `R2dbcRepository`, `findById`/`findAll` are still banned by convention.

**A database that stops answering.** r2dbc-pool's own check before it hands out a connection
(`validation-depth=local`) only asks whether the socket is open, and a hung host or a network
partition keeps it open: a statement would wait on that connection with no bound and no error. The
kit sets `spring.r2dbc.pool.validation-depth=${DB_POOL_VALIDATION_DEPTH:remote}`: every connection
handed out is checked with a round trip first, within `max-acquire-time`, so such an outage fails as
`DATABASE_ERROR` within the acquire time (twice it, with Boot's one acquire retry), and a Kafka
listener retries it in place. The cost is one round trip per connection handed out. A statement
already running when the database stops answering is not covered (accepted: P50).

#### Repository

```java
public interface VitalSignR2dbcRepository extends OwnedRepository<VitalSignEntity> {

    @Query("""
            SELECT * FROM health_record.vital_sign
            WHERE patient_id = :patientId
              AND type = :type
              AND deleted_at IS NULL
            ORDER BY measured_at DESC
            """)
    Flux<VitalSignEntity> findLiveByPatientIdAndType(@Param("patientId") UUID patientId,
                                                     @Param("type") String type);
}
```

The fragment must be named exactly `<RepositoryInterfaceName>Impl`; a missing or misspelt
one fails context startup:

```java
@Repository
public class VitalSignR2dbcRepositoryImpl extends OwnedRepositoryCustomImpl<VitalSignEntity> {

    public VitalSignR2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                        ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, VitalSignEntity.class, "patientId", dateTimeProvider, auditor);
    }
}
```

A filtered, paged read from request parameters:

```java
Criteria criteria = DynamicCriteriaBuilder.buildSingleValueCriteria(entityTemplate, VitalSignEntity.class, filters,
        Set.of("type", "measuredAt"));               // this endpoint's filters; never the owner
return repository.selectOwnedByCriteria(patient.id(), criteria,
        PageRequest.of(page, size, Sort.by("measuredAt").descending()));
```

A pharmacist's pending-refill queue spans every patient, so it reads across owners. The port
method says so in its name, and only the pharmacist's use case calls it (accepted: P40):

```java
// PendingRefillPersistencePort
Flux<Refill> findPendingRefillsAcrossPatients(Pageable pageable);

// the adapter
Criteria pending = Criteria.where("status").is(RefillStatus.PENDING.name());
return repository.selectAcrossOwnersByCriteria(pending, pageable).map(mapper::toDomain);
```

The use case sits behind the `pharmacist` route; a test signs in as a patient and asserts that
route answers 403.

#### Transactions

On a method returning `Mono`/`Flux`, Spring runs it as a reactive transaction
through the `R2dbcTransactionManager` Boot configures:

```java
@Override
@Transactional
public Mono<VitalSignResponseDto> recordOwn(Caller caller, RecordVitalSignRequestDto request, IdempotencyKey key) {
    // The key's claim (first) and complete (last) are left out here: Idempotency, below.
    return resolvePatient(caller)
            .flatMap(patient -> persistencePort.create(VitalSign.create(patient.id(), …)))
            .flatMap(saved -> auditPort.changed(null, auditViewMapper.toView(saved), AuditAction.CREATED)   // §17
                    .thenReturn(saved))
            .map(responseMapper::toDto);
}
```

- `TransactionalOperator` (`.as(transactionalOperator::transactional)`) only where the boundary
  is part of a larger chain and cannot be a method.
- An outside side effect (an HTTP call, a message) is not undone by a rollback: use
  `Mono.usingWhen` compensation (§8).

#### Idempotency

The claim, the write and `complete` are one chain in the one reactive transaction:

```java
@Override
@Transactional
public Mono<VitalSignResponseDto> recordOwn(Caller caller, RecordVitalSignRequestDto request, IdempotencyKey key) {
    return idempotencyPort.claim(key)                                                  // first
            .flatMap(claim -> resolvePatient(caller).flatMap(patient -> claim instanceof Claim.Replay replay
                    ? persistencePort.findLiveByIdAndPatientId(replay.resultId(), patient.id())   // writes nothing
                            .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.VITAL_SIGN_NOT_FOUND)))
                            .map(responseMapper::toDto)
                    : persistencePort.create(VitalSign.create(patient.id(), …))
                            .map(responseMapper::toDto)
                            .flatMap(saved -> idempotencyPort.complete(key, RESULT_TYPE, saved.id(), 201)   // last
                                    .thenReturn(saved))));
}
```

- A client that disconnects mid-create cancels the chain, which rolls the transaction back and
  frees the key; the retry runs once (`IdempotencyIntegrationTest.cancelledFirstRequestReleasesTheKey`).
- The 5 s wait is a lock wait in the database, never a blocked thread.

#### Outbound HTTP adapters

Every adapter builds its `WebClient` from Boot's `WebClient.Builder`, which takes the kit's
`ClientHttpConnector` (`core/config/HttpClientConfig`): Reactor Netty on the named pool
`elioo-http-client`, so every call runs on a pool somebody sized. Never use `WebClient.create()`, a
connector of your own, or `.clientConnector(…)` on the injected builder: each leaves the pool. The
flag refresher keeps its own `elioo-flags` pool. The pool and its four properties
(`elioo.http-client.*`, with the same defaults) are the servlet stack's, in the property table
under `### Servlet` below: one pool per downstream host, a full pool refusing at once, a response
timeout between reads. The adapter wraps the call in its own timeout and its Resilience4j circuit
breaker, as in the example above.

```java
public DeviceHubClient(WebClient.Builder webClientBuilder, DeviceHubProperties properties) {
    this.webClient = webClientBuilder.baseUrl(properties.baseUrl()).build();
}
```

- **A full pool, a downstream silent too long** reach the adapter as Spring's
  `WebClientRequestException`; the cause is Reactor Netty's `PoolAcquirePendingLimitException` or
  Netty's `ReadTimeoutException`. The kit proves each against WireMock in `HttpClientConfigTest`.
- **Startup.** `core/config/PoolSettingsCheck` refuses to start when one of its six settings is
  not set: the four above, `spring.r2dbc.pool.max-size` and `spring.r2dbc.pool.max-acquire-time`
  (r2dbc-pool waits for a connection forever without it):
  `Pool setting missing: <property> (GUIDE §9: every pool size is set on purpose)`.

#### Cached client

`ReactiveCachedLookup<K, V>.get(key, load)` returns a `Mono<V>`; an empty `Mono` from `load` is
answered and not cached. It never blocks: Caffeine's `AsyncCache` holds completed futures, read
with `Mono.fromFuture`. A `Flux` call is cached as one list:

```java
// Device readings per patient: the hub updates them hourly, so 5 minutes old is fine, and up to
// an hour old while the hub is down is better than no readings.
this.readings = cachedLookups.create("device-hub");   // ReactiveCachedLookup<String, List<DeviceReadingDto>>

return readings.get(patientId, id -> client.readings(id)
                .timeout(TIMEOUT)
                .transformDeferred(CircuitBreakerOperator.of(deviceHubCircuitBreaker))
                .collectList()
                .filter(found -> !found.isEmpty()))
        .flatMapMany(Flux::fromIterable)
        .map(DeviceReadingDto::toDomain)
        .doOnError(e -> log.error("Device hub call failed: patientId={}", patientId, e))
        .onErrorMap(e -> new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Device hub unavailable", e));
```

Transient, on this stack: `WebClientRequestException`, a `WebClientResponseException` with a 5xx
status, `CallNotPermittedException` (an open circuit) or `TimeoutException` (the adapter's
`timeout`), anywhere in the cause chain.

### Servlet

#### The base layer

The same API, without `Mono`/`Flux`, on Spring Data JDBC. `Criteria` is the same
`org.springframework.data.relational.core.query.Criteria` the reactive layer takes.

```java
// core/base/OwnedRepository.java: every read and write with its owner (accepted: P21)
@NoRepositoryBean
public interface OwnedRepository<T extends OwnedEntity>
        extends Repository<T, UUID>, OwnedRepositoryCustom<T> {

    <S extends T> S save(S entity);
}

// core/base/OwnedRepositoryCustom.java
public interface OwnedRepositoryCustom<T extends OwnedEntity> {
    Optional<T> findLiveByIdAndOwner(UUID id, UUID ownerId);
    Optional<T> findOwnedForUpdate(UUID id, UUID ownerId);   // SELECT … FOR UPDATE, then the live read; needs a transaction
    List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable);
    List<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria);
    long countOwnedByCriteria(UUID ownerId, Criteria criteria);
    List<T> selectAcrossOwnersByCriteria(Criteria criteria, Pageable pageable);   // accepted: P40
    long countAcrossOwnersByCriteria(Criteria criteria);
    T updateOwned(UUID id, UUID ownerId, Map<String, Object> fields);
}

// core/base/GenericRepository.java (entities with no owner): no findById, no findAll, no deleteById
@NoRepositoryBean
public interface GenericRepository<T extends BaseEntity>
        extends Repository<T, UUID>, GenericRepositoryCustom<T> {

    <S extends T> S save(S entity);
}

// core/base/GenericRepositoryCustom.java
public interface GenericRepositoryCustom<T> {
    Optional<T> findLiveById(UUID id);
    Optional<T> findByIdForUpdate(UUID id);   // SELECT … FOR UPDATE, then the live read; needs a transaction
    List<T> selectByCriteria(Criteria criteria, Pageable pageable);
    List<T> selectByCriteria(Criteria criteria);
    long countByCriteria(Criteria criteria);
    T update(UUID id, Map<String, Object> fields);
}
```

`GenericRepository` extends the Spring Data marker `Repository`, not `CrudRepository` or
`ListCrudRepository`, so the unsafe inherited reads are not callable at all.

- **Reads** go through `JdbcAggregateTemplate` with a `Query` over the live-row `Criteria`
  (`findOne`, `findAll`, `count`): values bound, columns from the mapping. The live filter comes
  first and the caller's criteria are nested under it as one group
  (`deleted_at IS NULL AND (label = ? OR label = ?)`), so an OR cannot reach a deleted row.
- **Sort.** Every `Sort.Order` property is resolved through the entity mapping before any SQL is
  built; a name the entity does not map (a column name such as `deleted_at`, a typo, any text from
  a request) is `FIELD_INVALID` naming it. Spring Data JDBC itself writes an unmapped sort property
  into `ORDER BY` unquoted, behind a character check only
  (`ORDER BY "health_record"."vital_sign".nope`): a 500 for bad SQL instead of a 400, and text the
  client chose inside the statement.
- **Partial update.** `JdbcAggregateTemplate` has no criteria-based partial update, so `update`
  and `updateOwned` build the `UPDATE` with `JdbcClient`. The table and every column come from
  the entity mapping, quoted as Spring Data JDBC quotes them on PostgreSQL, never from a caller's
  text. The id, an audit column or a key the entity does not map is `FIELD_INVALID`, and then
  nothing is written. Every value is bound, converted as Spring Data JDBC writes that property
  (an `Instant` as a timestamp). `updated_at` and `updated_by` are stamped from the same
  `DateTimeProvider` and `AuditorAware`. The statement is
  `WHERE id = :id [AND <owner column> = :owner] AND deleted_at IS NULL`; zero rows is
  `NOT_FOUND`, and the row is read back without the live filter, so a soft delete returns it.
  No keys reads the live row or answers `NOT_FOUND`.
- **Auditing.** `core/config/AuditingConfig` is `@EnableJdbcAuditing` with an
  `AuditorAware<String>` that reads the caller from `SecurityContextHolder` (`system` when there is
  none) and a `DateTimeProvider` from the `Clock`. The security context belongs to the request's
  own thread: work handed to an executor does not carry it and is written as `system`.
- **A pool with no free connection.** A call that waits longer than
  `spring.datasource.hikari.connection-timeout` fails with `CannotGetJdbcConnectionException`.
  The adapter maps it to `DATABASE_ERROR` like any database error; one that reaches
  `GlobalExceptionHandler` unwrapped is 500 `DATABASE_ERROR` as well, on both stacks (accepted: P38).

The kit proves all of this against Postgres in `BaseRepositoryIntegrationTest`, on a probe table
the test creates and drops.

#### Repository

`@Query` is `org.springframework.data.jdbc.repository.query.Query`; a query method returns a
`List`, an `Optional` or a single value.

```java
public interface VitalSignJdbcRepository extends OwnedRepository<VitalSignEntity> {

    @Query("""
            SELECT * FROM health_record.vital_sign
            WHERE patient_id = :patientId
              AND type = :type
              AND deleted_at IS NULL
            ORDER BY measured_at DESC
            """)
    List<VitalSignEntity> findLiveByPatientIdAndType(@Param("patientId") UUID patientId,
                                                     @Param("type") String type);
}
```

The fragment, named exactly `VitalSignJdbcRepositoryImpl`:

```java
@Repository
public class VitalSignJdbcRepositoryImpl extends OwnedRepositoryCustomImpl<VitalSignEntity> {

    public VitalSignJdbcRepositoryImpl(JdbcAggregateTemplate template, JdbcClient jdbcClient,
                                       DateTimeProvider dateTimeProvider, AuditorAware<String> auditor) {
        super(template, jdbcClient, VitalSignEntity.class, "patientId", dateTimeProvider, auditor);
    }
}
```

A filtered, paged read from request parameters:

```java
Criteria criteria = DynamicCriteriaBuilder.buildSingleValueCriteria(jdbcAggregateTemplate, VitalSignEntity.class,
        filters, Set.of("type", "measuredAt"));      // this endpoint's filters; never the owner
return repository.selectOwnedByCriteria(patient.id(), criteria,
        PageRequest.of(page, size, Sort.by("measuredAt").descending()));
```

A pharmacist's pending-refill queue spans every patient, so it reads across owners. The port
method says so in its name, and only the pharmacist's use case calls it (accepted: P40):

```java
// PendingRefillPersistencePort
Page<Refill> findPendingRefillsAcrossPatients(Pageable pageable);

// the adapter
Criteria pending = Criteria.where("status").is(RefillStatus.PENDING.name());
List<Refill> rows = repository.selectAcrossOwnersByCriteria(pending, pageable).stream().map(mapper::toDomain).toList();
return PageableExecutionUtils.getPage(rows, pageable, () -> repository.countAcrossOwnersByCriteria(pending));
```

The use case sits behind the `pharmacist` route; a test signs in as a patient and asserts that
route answers 403.

#### Port and adapter

The port speaks plain values: the created `VitalSign`, an `Optional` for a read that may miss, a
`Page` for a list read by the caller's `Pageable`. An `AppException` passes through unchanged: the
base layer's own refusal (a sort property the entity does not map, `FIELD_INVALID`) is the caller's
error. Every other failure (a `DataAccessException`, a pool with no free connection included, or a
row the mapper cannot read back, such as a type the code no longer knows) is logged once at ERROR
with the exception and thrown as `AppException(DATABASE_ERROR, detail, cause)`, and a constraint
violation is `CONFLICT` (below): the same codes the reactive adapter answers.

```java
@Override
public VitalSign create(VitalSign vitalSign) {
    try {
        VitalSign saved = mapper.toDomain(repository.save(mapper.toEntity(vitalSign)));
        log.debug("Vital sign persisted: id={}", saved.getId());
        return saved;
    } catch (AppException e) {
        throw e;
    } catch (RuntimeException e) {
        // Spring Data JDBC wraps a failed statement in DbActionExecutionException: the
        // constraint violation is its cause.
        if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
            throw refused(vitalSign, dataAccess);
        }
        log.error("Vital sign insert failed: id={}, patientId={}", vitalSign.getId(), vitalSign.getPatientId(), e);
        throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to save vital sign", e);
    }
}

@Override
public Page<VitalSign> findLiveByPatientIdAndType(UUID patientId, VitalSignType type, Pageable pageable) {
    Criteria ofType = Criteria.where("type").is(type.name());
    try {
        List<VitalSign> rows = repository.selectOwnedByCriteria(patientId, ofType, pageable).stream()
                .map(mapper::toDomain)
                .toList();
        return PageableExecutionUtils.getPage(rows, pageable, () -> repository.countOwnedByCriteria(patientId, ofType));
    } catch (AppException e) {
        throw e;
    } catch (RuntimeException e) {
        log.error("Vital sign read failed: patientId={}", patientId, e);
        throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to list vital signs", e);
    }
}
```

#### Constraint violations

`repository.save(…)` reports a refused statement as Spring Data JDBC's
`DbActionExecutionException`, with the `DataIntegrityViolationException` as its cause, so the
adapter asks `dataAccess.contains(DataIntegrityViolationException.class)` instead of catching the
type. The
mapping is the same as on the reactive stack: WARN with the constraint's name and ids, `CONFLICT`,
the driver's exception dropped (accepted: P17).

```java
private AppException refused(VitalSign vitalSign, DataAccessException e) {
    log.warn("Vital sign insert refused: constraint={}, id={}, patientId={}",
            ErrorCodes.constraintName(e), vitalSign.getId(), vitalSign.getPatientId());
    return new AppException(ErrorCode.CONFLICT);
}
```

#### Transactions

On a plain method, Spring runs `@Transactional` through the `DataSource` transaction manager Boot
configures, on the request's own thread: every repository call and `JdbcClient` statement inside
it uses the same connection.

```java
@Override
@Transactional
public VitalSignResponseDto recordOwn(Caller caller, RecordVitalSignRequestDto request, IdempotencyKey key) {
    // The key's claim (first) and complete (last) are left out here: Idempotency, below.
    PatientRefDto patient = resolvePatient(caller);
    VitalSign saved = persistencePort.create(VitalSign.create(patient.id(), …));
    auditPort.changed(null, auditViewMapper.toView(saved), AuditAction.CREATED);   // §17
    return responseMapper.toDto(saved);
}
```

- The transaction holds its pool connection until it ends, so keep outbound HTTP calls out of
  it where the use case allows: a slow downstream call inside one holds a database connection
  for as long as the call takes.
- An outside side effect (an HTTP call, a message) is not undone by a rollback: undo it with a
  compensating call (§8).

#### Idempotency

The claim runs on the transaction's own connection, so it commits or rolls back with the write:

```java
@Override
@Transactional
public VitalSignResponseDto recordOwn(Caller caller, RecordVitalSignRequestDto request, IdempotencyKey key) {
    Claim claim = idempotencyPort.claim(key);                                          // first
    PatientRefDto patient = resolvePatient(caller);
    if (claim instanceof Claim.Replay replay) {                                        // writes nothing
        return persistencePort.findLiveByIdAndPatientId(replay.resultId(), patient.id())
                .map(responseMapper::toDto)
                .orElseThrow(() -> new AppException(ErrorCode.VITAL_SIGN_NOT_FOUND));
    }
    VitalSignResponseDto saved = responseMapper.toDto(persistencePort.create(VitalSign.create(patient.id(), …)));
    idempotencyPort.complete(key, RESULT_TYPE, saved.id(), 201);                       // last
    return saved;
}
```

- A retry waiting on the key holds its request's virtual thread and one pooled connection for up
  to 5 s, then answers 409 `IDEMPOTENCY_IN_PROGRESS`.

#### Outbound HTTP adapters

Every adapter builds its `RestClient` from the kit's `RestClient.Builder`
(`core/config/HttpClientConfig`): Reactor Netty underneath (`ReactorClientHttpRequestFactory`),
never the JDK `HttpClient`, and never a `RestClient.create()` or a request factory of its own,
which would run on a pool nobody sized. The builder takes Boot's `RestClientCustomizer`s
(message converters, observation), as Boot's own builder would.

The sized pool is that `RestClient.Builder` bean and nothing else. These leave it, so never use
them: `RestClientSsl.fromBundle(…)` (it sets Boot's own request factory), calling
`.requestFactory(…)` on the injected builder, `RestClient.create()` or `RestClient.builder()`, Boot's
HTTP service clients (`@ImportHttpServices`), and the `spring.http.clients.*` properties (they set
Boot's request factory, which this builder does not use). A downstream that needs a TLS bundle or
other client settings of its own is a proposal, not a second client.

```java
public DeviceHubClient(RestClient.Builder restClientBuilder, DeviceHubProperties properties) {
    this.restClient = restClientBuilder.baseUrl(properties.baseUrl()).build();
}
```

The pool is one named `ConnectionProvider` (`elioo-http-client`), with one pool per downstream
host, set by four properties in `application.properties` (the pool rule, below):

| Property | Default | What it does |
|---|---|---|
| `elioo.http-client.max-connections` | 50 | connections per downstream host |
| `elioo.http-client.pending-acquire-max-count` | 100 | calls that may queue for a connection; one more fails at once |
| `elioo.http-client.connect-timeout` | 2s | to open a connection, and the longest a queued call waits for one |
| `elioo.http-client.response-timeout` | 5s | the longest a downstream may stay silent (between reads, not the whole call) |

The two timeouts bound connecting and each silence, not the whole call: a downstream that
trickles bytes keeps the call going, so the total-time bound is the adapter's own timeout. The kit
closes a connection idle for 30 s (below the 60 s idle timeout of Tomcat and common load balancers,
so a call never gets one the other side has closed or dropped) or open for 5 min (so calls spread
over new pods behind a Kubernetes Service), and the pool's gauges
(`reactor.netty.connection.provider.*`, tag `name=elioo-http-client`) are on. The adapter wraps the
call in its own timeout and its Resilience4j circuit breaker and maps every failure to
`DOWNSTREAM_UNAVAILABLE` (accepted: P6), in the synchronous form:

```java
try {
    List<DeviceReadingDto> readings = deviceHubCircuitBreaker
            .executeSupplier(() -> withinTimeout(() -> client.readings(patientId, since)));
    log.debug("Device readings fetched: patientId={}", patientId);
    return readings.stream().map(DeviceReadingDto::toDomain).toList();
} catch (RuntimeException e) {
    // A transport failure, an error status or the timeout (RestClientException), an open circuit
    // (CallNotPermittedException) or a reply toDomain refuses: the remote is not usable.
    log.error("Device hub call failed: patientId={}", patientId, e);
    throw new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Device hub unavailable", e);
}
```

`withinTimeout` bounds the whole call. A blocking call cannot time itself out, so it runs on its
own virtual thread (a `SimpleAsyncTaskExecutor` with virtual threads and Spring's
`ContextPropagatingTaskDecorator`, so the outbound request carries the trace), with the request's
MDC copied in (§7); the adapter waits `Future.get(timeout)`, and past it cancels the call with an
interrupt, which cancels the exchange, and throws `ResourceAccessException`, so the breaker counts
it and the `catch` above maps it like any transport failure. The template is
`templates/servlet/main/adapter/out/api/{{Remote}}ClientAdapter.java`; its WireMock test proves the
whole-call bound against a reply that trickles in, and the open circuit (§11).

- **A full pool, a queue that waited too long, a downstream silent too long** all reach the
  adapter as Spring's `ResourceAccessException` (a `RestClientException`); the cause is Reactor
  Netty's `PoolAcquirePendingLimitException`, `PoolAcquireTimeoutException` or Netty's
  `ReadTimeoutException`. The kit proves each one against WireMock in `HttpClientConfigTest`.
- **An error status** from the downstream is a `RestClientResponseException`
  (`HttpClientErrorException` or `HttpServerErrorException`), also a `RestClientException`: map it
  the same way unless the port gives that status a meaning. The kit's status handler gives it the
  message `<status> <reason> from <method> <uri>`, as `WebClientResponseException` on the reactive
  stack, not Spring's default `<status> <reason>: <body>`: the adapter logs the exception with its
  message (D17), and a downstream's error body may carry personal or health data (F14). A port that
  gives a status a meaning reads the body with `getResponseBodyAsString()` and never logs it.
- **Startup.** `core/config/PoolSettingsCheck` refuses to start when one of the four, or the
  database pool's `spring.datasource.hikari.maximum-pool-size`, is not set:
  `Pool setting missing: <property> (GUIDE §9: every pool size is set on purpose)`.

#### Cached client

`CachedLookup<K, V>.get(key, load)` returns an `Optional<V>`; an empty `Optional` from `load` is
answered and not cached (`Optional.ofNullable`, so a remote that answers no body is empty, not a
`NullPointerException`). The cache wraps the breaker call inside the adapter's `try`, so a failure
it does not cover is mapped as before. Key it by everything the call depends on, and only where that
key repeats: a key that changes on every call (a `since` computed from now) never hits. An adapter
with a package-private test constructor takes `CachedLookups` there too:

```java
// Device readings per patient: the hub updates them hourly, so 5 minutes old is fine, and up to
// an hour old while the hub is down is better than no readings.
this.readings = cachedLookups.create("device-hub");   // CachedLookup<String, List<DeviceReadingDto>>

try {
    List<DeviceReadingDto> found = readings.get(patientId, id -> Optional.ofNullable(deviceHubCircuitBreaker
                    .executeSupplier(() -> withinTimeout(() -> client.readings(id))))
                    .filter(dtos -> !dtos.isEmpty()))
            .orElse(List.of());
    return found.stream().map(DeviceReadingDto::toDomain).toList();
} catch (RuntimeException e) {
    log.error("Device hub call failed: patientId={}", patientId, e);
    throw new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Device hub unavailable", e);
}
```

Transient, on this stack: `ResourceAccessException` (unreachable, a full pool, a silence, the
adapter's own timeout), `HttpServerErrorException` (a 5xx), `CallNotPermittedException` (an open
circuit) or `TimeoutException`, anywhere in the cause chain.

### Rules

- **Convention** Every repository is `OwnedRepository<E>` (rows that belong to someone) or `GenericRepository<E>` (no owner), plus a fragment named exactly `{Name}Impl` extending `OwnedRepositoryCustomImpl<E>` or `BaseRepositoryCustomImpl<E>`.
- **Enforced** An `OwnedEntity`'s repository is never a `GenericRepository`, so no owned row is read or updated by id alone (`ArchitectureTest.owned_entities_use_owned_repositories`). (accepted: P21)
- **Enforced (kit)** `updateOwned` refuses the owner column as a key: a row cannot be moved to another owner (the template's `…PersistenceIntegrationTest`). (accepted: P21)
- **Enforced (kit)** `DynamicCriteriaBuilder` takes each endpoint's allow-list of filter keys and refuses any other (`DynamicCriteriaBuilderTest`); the owner is never on it. A value is converted to its property's type (text, numbers, `Instant`, `LocalDate`, `UUID`, enums; a boolean is `true` or `false` only) or refused 400 `FIELD_INVALID` naming the property, never read as something else. (accepted: P21)
- **Enforced (kit)** The kit's `GenericRepository` exposes no `findById`/`findAll`; reads go through `findLiveById`, `findByIdForUpdate`, `selectByCriteria`, `countByCriteria` or a hand-written query.
- **Enforced (kit)** [servlet] `update`/`updateOwned` build their `UPDATE` with `JdbcClient` from the entity mapping only: columns quoted as Spring Data JDBC quotes them, values bound, `updated_at`/`updated_by` stamped, the owner and `deleted_at IS NULL` in the `WHERE`; the id, an audit column or an unmapped key is `FIELD_INVALID` and nothing is written (`BaseRepositoryIntegrationTest`).
- **Enforced (kit)** [servlet] Every sort property is resolved through the entity mapping before any SQL is built; an unmapped one is `FIELD_INVALID` naming it, never written into `ORDER BY` (`BaseRepositoryIntegrationTest`).
- **Enforced (kit)** `selectAcrossOwnersByCriteria`/`countAcrossOwnersByCriteria` read every owner's rows through the live filter and resolve every sort property through the entity mapping (`BaseRepositoryIntegrationTest`). (accepted: P40)
- **Enforced (kit)** `findByIdForUpdate`/`findOwnedForUpdate` lock the live row (`SELECT … FOR UPDATE`) until the transaction ends, read it after the lock, and refuse to run outside a transaction (`BaseRepositoryIntegrationTest`).
- **Convention** A read across owners is called only from a use case behind a non-owner role's route, through a port method whose name says so (`findPendingRefillsAcrossPatients`), with a test that the owner's route cannot reach it. (accepted: P40)
- **Enforced** No call to `findById`, `findAll` or `deleteById` on a Spring Data repository outside `core.base` (`ArchitectureTest.no_unfiltered_repository_reads`). (accepted: P14)
- **Convention** Every hand-written query filters `deleted_at IS NULL` and names the schema (without tenancy; §18).
- **Convention** Updates go by id (and owner) through `updateOwned(id, ownerId, fields)` or `update(id, fields)`, which resolve keys through the entity mapping and skip deleted rows; there is no `updateByFilter`. (accepted: P10, P21)
- **Convention** Never `BaseService`, `BaseUseCase` or `BaseController` in a new slice; no base adapter in the kit.
- **Enforced** Entities live in `adapter.out.persistence.entity` (ArchitectureTest).
- **Convention** Each entity is a `BaseEntity` (`Persistable<UUID>`) whose `isNew()` is `createdAt == null` with no side effect, with `@Table(schema, name)` (without tenancy; §18), audit columns and `deleted_at`.
- **Convention** New ids are UUIDv7 from `Ids.newId()`, assigned by the domain's `create(…)`, stored as `uuid`. (decided: D10)
- **Convention** Audit columns are filled by Spring Data auditing from the caller and the `Clock` (`AuditingConfig`, kit), and `updateOwned`/`update` stamp them too; the template's `…AuditingIntegrationTest` checks the stored values, that a row without them is refused and that an update stamps them. (decided: D11)
- **Convention** Ports are narrow and slice-specific, in domain types; every read that serves a caller takes the owner in the query.
- **Enforced (kit)** Mapping is MapStruct with `-Amapstruct.unmappedTargetPolicy=ERROR`: an entity or DTO field nobody maps fails the compile (violation fixture `mapstruct_unmapped_target`). (decided: D9)
- **Enforced** Into the domain only through `create(…)` or `restore(…)`; `restore(…)` only in the persistence adapter (`domain_restore_only_from_persistence`). (decided: D5, D9, accepted: P22)
- **Enforced (kit)** A `PublishedEntity`'s `version` starts at 1 on insert and is incremented by every `update` and `updateOwned` in the same statement; it is never a field key and nothing exposes it to clients (`BaseRepositoryIntegrationTest`). A publish counter, not optimistic locking. (accepted: P50)
- **Convention** Adapters map a constraint violation to `AppException(CONFLICT)` and log WARN with the constraint's name and ids, dropping the driver's exception (accepted: P17); every other database error becomes `AppException(DATABASE_ERROR, detail, cause)`, logged once at ERROR with the exception.
- **Convention** Adapters log ids at DEBUG, never whole objects. (accepted: P11)
- **Convention** `@Transactional` on the application service method that is one unit of work. (decided: D8)
- **Convention** In a marked use case `IdempotencyPort.claim(key)` is the first call inside its `@Transactional` method and `complete(…)` the last; a replay re-reads the resource through the owner-scoped read and writes nothing. (accepted: P44)
- **Enforced (kit)** A transaction that claimed a key and did not complete it fails before commit and rolls back; only committed results are remembered (`IdempotencyIntegrationTest`). (accepted: P44)
- **Enforced** Only the kit's store is used for `idempotency_key`: no class outside `core.idempotency` depends on `IdempotencyStore` (`ArchitectureTest.idempotency_store_is_the_kits`; violation fixture `idempotency_store_is_the_kits`); raw SQL on the table elsewhere is not caught. The table is a stated exception to the table rules: no UUIDv7 id, no audit columns, no `deleted_at`. (accepted: P44)
- **Convention** [reactive] `TransactionalOperator` only inside a larger chain. (decided: D8)
- **Convention** No repository call per row of a list (a per-row `flatMap`, a loop); batch by ids.
- **Convention** Every outbound HTTP call has a timeout and a Resilience4j circuit breaker, and maps failures to `DOWNSTREAM_UNAVAILABLE`. (accepted: P6)
- **Enforced (kit)** Every cache declares its size and expiry: `elioo.cache.<name>.max-size` and `.expire-after-write` are set, or the service refuses to start naming them; a malformed or out-of-range value is refused the same way (`CachedLookupsTest`). (accepted: P45)
- **Enforced (kit)** Errors, not-found and empty results are never cached; a stale value is served only for a transient failure, within `serve-stale-for` (default 1 h), and counted (`CachedLookupTest`). (accepted: P45)
- **Convention** A cache lives inside the outbound adapter (`adapter/out/api/<Remote>ClientAdapter`), never in the port or the application layer; a comment at it says what it caches and why it may be that stale. (accepted: P45)
- **Convention** Data many services need: a read model where the service consumes its events, a cached client where it does not, neither where it must never be stale. No service reads another service's Redis or database; personal data is cached in memory only. (accepted: P45)
- **Enforced (kit)** [servlet] Every pool size is set on purpose, never left at a library default. The database pool (HikariCP `spring.datasource.hikari.maximum-pool-size`) and the HTTP-client pool (`elioo.http-client.max-connections`, `pending-acquire-max-count`, `connect-timeout`, `response-timeout`) are each set in `application.properties` from an environment variable with a stated default. A kit startup check refuses to start when any of them is not set explicitly in the environment's property sources, the same way standard mode refuses to start without a JWT audience (`PoolSettingsCheck`; violation fixtures `db_pool_size_not_set`, `http_client_pool_not_set`).
- **Enforced (kit)** [reactive] Every pool size is set on purpose, never left at a library default. The database pool (r2dbc-pool `spring.r2dbc.pool.max-size` and `max-acquire-time`, which is otherwise a wait forever) and the HTTP-client pool (`elioo.http-client.max-connections`, `pending-acquire-max-count`, `connect-timeout`, `response-timeout`) are each set in `application.properties` from an environment variable with a stated default. A kit startup check refuses to start when any of them is not set explicitly in the environment's property sources (`PoolSettingsCheck`; violation fixtures `db_pool_size_not_set`, `http_client_pool_not_set`). (accepted: P36)
- **Convention** [reactive] The database pool checks each connection with a round trip before handing it out (`spring.r2dbc.pool.validation-depth=remote`), so a database that stops answering fails within `max-acquire-time` instead of hanging. (accepted: P50)
- **Convention** Database pool size: start near the database server's CPU cores × 2. The pools of all replicas of all services on one database together stay below PostgreSQL's `max_connections`, with headroom for migrations and admin sessions. Measure, then adjust.
- **Convention** HTTP-client pool size: no more connections than the downstream service can serve, plus a pending-acquire limit so queued calls fail fast instead of waiting forever.
- **Convention** `SafeRepository<E>` is the target base layer; until it exists, the kit's `core/base/` is used.
