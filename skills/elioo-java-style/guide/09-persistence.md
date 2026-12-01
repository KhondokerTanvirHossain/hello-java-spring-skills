## 9. Persistence

R2DBC on PostgreSQL. Reads are live-row only, writes go by id, and the database is reached
only from `adapter/out/persistence`.

### The base layer: what to build on

| Piece | Rule | Why |
|---|---|---|
| `OwnedRepository<E>` + `{Name}Impl extends OwnedRepositoryCustomImpl<E>` | Every entity whose rows belong to someone (`implements OwnedEntity`) | Every read and write names the owner; there is no `findLiveById(id)` or `update(id, …)` to reach another owner's row (accepted: P21) |
| `GenericRepository<E>` + `{Name}Impl extends BaseRepositoryCustomImpl<E>` | Entities with no owner (reference data, the owner table itself) | Reads, counts and paging are scoped to live rows in one place |
| `findLiveByIdAndOwner` / `selectOwnedByCriteria` / `countOwnedByCriteria` (owned); `selectByCriteria` / `countByCriteria` / `findLiveById` (not owned) | Every read the repository's own `@Query` methods do not cover; never `findAll()` or `findById()` | The inherited Spring Data reads skip the `deleted_at` filter |
| `updateOwned(id, ownerId, fields)` / `update(id, fields)` | Partial updates | Every key is resolved through the entity mapping; unknown keys, audit columns and the owner column are rejected; deleted rows are not touched |
| `DynamicCriteriaBuilder` | Filters that come from a request | Takes the endpoint's allow-list of keys; rejects any other key, the owner column included (accepted: P21) |
| A narrow, slice-specific port + hand-written adapter | Always | The port says what the slice does, nothing more |
| `BasePersistenceAdapter` / `BasePersistencePort` | Not in the kit. In an existing repo that has them: only for plain lookup tables | They expose a dozen operations, and their id lookup returned deleted rows |
| `BaseService` / `BaseUseCase` / `BaseController` | Never in a new slice | Business rules hidden in inherited hooks; generic endpoints with no authorisation |
| `updateByFilter` | Never; removed | Filter keys reached the SQL text unchecked, it updated deleted rows, and it was a mass update over HTTP |
| `SafeRepository<E>` (in `shared/db-starter`) | The target that replaces the rows above; built and proven first in a separate project | Unsafe methods are not in its API at all; allow-listed fields; live rows only; audit columns from context; a batch loader against N+1; statement-count tests |

Until `SafeRepository<E>` exists, the kit's `core/base/` is the base layer:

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
    Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable);
    Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria);
    Mono<Long> countOwnedByCriteria(UUID ownerId, Criteria criteria);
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
    Flux<T> selectByCriteria(Criteria criteria, Pageable pageable);
    Flux<T> selectByCriteria(Criteria criteria);
    Mono<Long> countByCriteria(Criteria criteria);
    Mono<T> update(UUID id, Map<String, Object> fields);
}
```

`GenericRepository` extends the Spring Data marker `Repository`, not `R2dbcRepository`, so
the unsafe inherited reads are not callable at all. In a repo whose `GenericRepository` still
extends `R2dbcRepository`, `findById`/`findAll` are still banned by convention.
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
  always named.
- `implements BaseEntity` (which is `Persistable<UUID>`); `isNew()` is `createdAt == null`,
  with **no side effect**: auditing asks it before the insert, so an `isNew()` that minted the
  id would turn the insert into an update.
- `@Column("snake_case")` on every field.
- Audit columns filled by Spring Data auditing (decided: D11): `@CreatedBy` `created_by`,
  `@CreatedDate` `created_at`, `@LastModifiedBy` `updated_by`, `@LastModifiedDate`
  `updated_at`; and `deleted_at` (NULL = live). `core/config/AuditingConfig` takes the caller
  from the security context (`system` when there is none) and the time from the `Clock`.
- `@Data @NoArgsConstructor @AllArgsConstructor`; no logic beyond `isNew()`.

```java
@Table(schema = "health_record", name = "vital_sign")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class VitalSignEntity implements BaseEntity {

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

`{{Feature}}R2dbcRepository extends OwnedRepository<{{Feature}}Entity>` plus the queries
criteria cannot express. Every hand-written query filters `deleted_at IS NULL`, names the
schema, and takes the owner when it serves a caller. No logging in a repository interface.

Spring Data's `findById`, `findAll` and `deleteById` skip the soft-delete filter, so
`GenericRepository` does not expose them and `ArchitectureTest.no_unfiltered_repository_reads`
fails the build on a call to them outside `core.base` (a repository that still extends
`R2dbcRepository` is caught too). Use `findLiveById` and `selectByCriteria`. (accepted: P14)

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

### Port and adapter

- The port (`application/port/out/{{Feature}}PersistencePort`) has only the operations
  the slice needs, named for what they do (`create`, `findLiveByPatientIdAndType`), in
  domain types.
- Every read that serves a caller takes the owner and puts it in the query
  (`findLiveByIdAndOwner(id, patientId)`): another owner's id reads as empty, and the
  service answers `*_NOT_FOUND`, never 403, so a record's existence is not revealed.
- The adapter implements it, maps through its `*EntityMapper` (MapStruct writes domain →
  entity; entity → domain is a `default` method calling the domain's `restore(…)`), and turns
  every database error into
  `AppException(ErrorCode.DATABASE_ERROR, detail, cause)`, logging ERROR with the exception
  once, here.
- Logs: DEBUG for reads and writes with ids; ERROR with the exception where it fails; never
  the object.

```java
@Override
public Mono<VitalSign> create(VitalSign vitalSign) {
    return repository.save(toEntity(vitalSign))
            .map(this::toDomain)
            .doOnSuccess(saved -> log.debug("Vital sign persisted: id={}", saved.getId()))
            .doOnError(e -> log.error("Vital sign insert failed: patientId={}", vitalSign.getPatientId(), e))
            .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save vital sign", e));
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
(decided: D8). On a method returning `Mono`/`Flux`, Spring runs it as a reactive transaction
through the `R2dbcTransactionManager` Boot configures:

```java
@Override
@Transactional
public Mono<VitalSignResponseDto> recordOwn(Caller caller, RecordVitalSignRequestDto request) {
    return resolvePatient(caller)
            .flatMap(patient -> persistencePort.create(VitalSign.create(patient.id(), …)))
            .flatMap(saved -> auditPort.record(saved.getId()).thenReturn(saved))
            .map(responseMapper::toDto);
}
```

- On the service, never on a controller or an adapter: the use case decides what is one unit.
- `TransactionalOperator` (`.as(transactionalOperator::transactional)`) only where the boundary
  is part of a larger chain and cannot be a method.
- An outside side effect (an HTTP call, a message) is not undone by a rollback: use
  `Mono.usingWhen` compensation (§8).

### Constraint violations

A write the database refuses by a constraint is a conflict, not a fault (accepted: P17): the
adapter maps `DataIntegrityViolationException` to `AppException(ErrorCode.CONFLICT)` (409) and
logs WARN with the constraint's name and ids only:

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

### N+1

Never call a repository inside `flatMap` over a list of rows. Collect the ids and read once
with `selectByCriteria(Criteria.where("patientId").in(ids))`, then join in memory.

### Outbound HTTP adapters

`adapter/out/api/{{Remote}}ClientAdapter` implements a `*ClientPort`. `client/` holds the
`WebClient` calls, `dto/` the wire shapes with `toDomain()`. Every outbound call has a
timeout and a circuit breaker; a failure is logged ERROR with the exception here and mapped
to `AppException(DOWNSTREAM_UNAVAILABLE, detail, cause)`.

```java
return client.readings(patientId, since)
        .timeout(TIMEOUT)
        .transformDeferred(CircuitBreakerOperator.of(deviceHubCircuitBreaker))
        .map(DeviceReadingDto::toDomain)
        .doOnComplete(() -> log.debug("Device readings fetched: patientId={}", patientId))
        .doOnError(e -> log.error("Device hub call failed: patientId={}", patientId, e))
        .onErrorMap(e -> new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Device hub unavailable", e));
```

Templates: `templates/reactive/main/adapter/out/persistence/…`, `templates/common/main/adapter/out/persistence/…`, `templates/reactive/main/adapter/out/api/{{Remote}}ClientAdapter.java`.
Kit: `kit/common/src/main/java/{{rootPath}}/core/base/`, `kit/reactive/src/main/java/{{rootPath}}/core/base/`.

### Rules

- **Convention** Every repository is `OwnedRepository<E>` (rows that belong to someone) or `GenericRepository<E>` (no owner), plus a fragment named exactly `{Name}Impl` extending `OwnedRepositoryCustomImpl<E>` or `BaseRepositoryCustomImpl<E>`.
- **Enforced** An `OwnedEntity`'s repository is never a `GenericRepository`, so no owned row is read or updated by id alone (`ArchitectureTest.owned_entities_use_owned_repositories`). (accepted: P21)
- **Enforced (kit)** `updateOwned` refuses the owner column as a key: a row cannot be moved to another owner (the template's `…PersistenceIntegrationTest`). (accepted: P21)
- **Enforced (kit)** `DynamicCriteriaBuilder` takes each endpoint's allow-list of filter keys and refuses any other (`DynamicCriteriaBuilderTest`); the owner is never on it. (accepted: P21)
- **Enforced (kit)** The kit's `GenericRepository` exposes no `findById`/`findAll`; reads go through `findLiveById`, `selectByCriteria`, `countByCriteria` or a hand-written query.
- **Enforced** No call to `findById`, `findAll` or `deleteById` on a Spring Data repository outside `core.base` (`ArchitectureTest.no_unfiltered_repository_reads`). (accepted: P14)
- **Convention** Every hand-written query filters `deleted_at IS NULL` and names the schema.
- **Convention** Updates go by id (and owner) through `updateOwned(id, ownerId, fields)` or `update(id, fields)`, which resolve keys through the entity mapping and skip deleted rows; there is no `updateByFilter`. (accepted: P10, P21)
- **Convention** Never `BaseService`, `BaseUseCase` or `BaseController` in a new slice; no base adapter in the kit.
- **Enforced** Entities live in `adapter.out.persistence.entity` (ArchitectureTest).
- **Convention** Each entity is a `BaseEntity` (`Persistable<UUID>`) whose `isNew()` is `createdAt == null` with no side effect, with `@Table(schema, name)`, audit columns and `deleted_at`.
- **Convention** New ids are UUIDv7 from `Ids.newId()`, assigned by the domain's `create(…)`, stored as `uuid`. (decided: D10)
- **Convention** Audit columns are filled by Spring Data auditing from the caller and the `Clock` (`AuditingConfig`, kit), and `updateOwned`/`update` stamp them too; the template's `…AuditingIntegrationTest` checks the stored values, that a row without them is refused and that an update stamps them. (decided: D11)
- **Convention** Ports are narrow and slice-specific, in domain types; every read that serves a caller takes the owner in the query.
- **Enforced (kit)** Mapping is MapStruct with `-Amapstruct.unmappedTargetPolicy=ERROR`: an entity or DTO field nobody maps fails the compile (violation fixture `mapstruct_unmapped_target`). (decided: D9)
- **Enforced** Into the domain only through `create(…)` or `restore(…)`; `restore(…)` only in the persistence adapter (`domain_restore_only_from_persistence`). (decided: D5, D9, accepted: P22)
- **Convention** Adapters map a constraint violation to `AppException(CONFLICT)` and log WARN with the constraint's name and ids, dropping the driver's exception (accepted: P17); every other database error becomes `AppException(DATABASE_ERROR, detail, cause)`, logged once at ERROR with the exception.
- **Convention** Adapters log ids at DEBUG, never whole objects. (accepted: P11)
- **Convention** `@Transactional` on the application service method that is one unit of work. (decided: D8)
- **Convention** [reactive] `TransactionalOperator` only inside a larger chain. (decided: D8)
- **Convention** [reactive] No repository call inside a per-row `flatMap`; batch by ids.
- **Convention** Every outbound HTTP call has a timeout and a Resilience4j circuit breaker, and maps failures to `DOWNSTREAM_UNAVAILABLE`. (accepted: P6)
- **Convention** `SafeRepository<E>` is the target base layer; until it exists, the kit's `core/base/` is used.
