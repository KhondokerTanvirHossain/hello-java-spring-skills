## 4. Package layout, file by file

The root package is the service's package (`com.elioo.healthrecord`). Under it: the
application class, `core/`, then one package per feature slice. Sub-slices nest
(`persona/doctor/discovery`). Leave out any folder a slice does not need.

### The whole tree

```
services/health-record/                  (or the repo root, single module)
├── build.gradle
├── Dockerfile
├── rest.http                            one hand-run request per endpoint (§12)
├── src/main/java/com/elioo/healthrecord/
│   ├── HealthRecordApplication.java
│   ├── core/
│   │   ├── adapter/in/web/GlobalExceptionHandler.java
│   │   ├── base/                        BaseDomain, BaseEntity, GenericRepository,
│   │   │                                GenericRepositoryCustom, BaseRepositoryCustomImpl,
│   │   │                                OwnedEntity, OwnedRepository, OwnedRepositoryCustom,
│   │   │                                OwnedRepositoryCustomImpl, DynamicCriteriaBuilder
│   │   ├── config/                      ClockConfig, BaggageConfig, AuditingConfig, LoggingConfig,
│   │   │                                HttpClientConfig, PoolSettingsCheck, DatabaseAliases,
│   │   │                                PageableConfig (reactive) or PageSizeConfig (servlet)
│   │   ├── filters/                     IWebFilter, TraceIds, UserIdBaggage, RequestLogProperties,
│   │   │                                MDCKeys, HeaderNames
│   │   ├── logging/                     ContextPropagationConfig, BaggagePropagationConfig (reactive only)
│   │   ├── security/                    SecurityConfig, Caller, CallerArgumentResolver, … (§6)
│   │   ├── response/                    ApiResponse, ApiMeta, ProblemDetail, PaginationMeta
│   │   ├── validation/                  ErrorCode, constraint/, rules/, validator/
│   │   ├── util/                        PiiMasker, Ids
│   │   ├── util/exception/              AppException, ErrorCodes
│   │   ├── event/                       in-process ApplicationEvents
│   │   ├── flags/                       the route gate, FeatureSwitches, @Unreleased (§15)
│   │   ├── messaging/                   only in a service that publishes or consumes (§16)
│   │   └── audit/                       only in a service that audits (§17); inside the messaging layer
│   ├── patient/                         another slice
│   ├── devicesync/adapter/out/api/      an outbound HTTP adapter
│   └── vitalsign/                       the example slice
│       ├── domain/
│       │   ├── VitalSign.java
│       │   └── VitalSignType.java
│       ├── application/
│       │   ├── port/in/VitalSignUseCase.java
│       │   ├── port/in/dto/request/RecordVitalSignRequestDto.java
│       │   ├── port/in/dto/response/VitalSignResponseDto.java
│       │   ├── port/out/VitalSignPersistencePort.java
│       │   ├── port/out/dto/VitalSignAuditView.java   only when it audits (§17)
│       │   └── service/VitalSignService.java
│       ├── adapter/
│       │   ├── in/controller/VitalSignController.java
│       │   ├── in/messaging/PatientChangeListener.java   only when it keeps a copy (§16)
│       │   ├── out/messaging/VitalSignChangeAdapter.java   only when it publishes (§16)
│       │   ├── out/messaging/VitalSignAuditAdapter.java   only when it audits (§17)
│       │   ├── out/persistence/VitalSignPersistenceAdapter.java
│       │   ├── out/persistence/entity/VitalSignEntity.java
│       │   ├── out/persistence/repository/VitalSignR2dbcRepository.java   VitalSignJdbcRepository on servlet
│       │   └── out/persistence/repository/VitalSignR2dbcRepositoryImpl.java   VitalSignJdbcRepositoryImpl on servlet
│       └── config/VitalSignSwitchConfig.java   only with a feature switch (§15)
├── src/main/resources/
│   ├── application.properties           + application-{local,dev,staging,prod}.properties
│   ├── logback-spring.xml
│   └── db/changelog/
│       ├── db.changelog-master.yaml
│       └── create-vital-sign-table.sql
├── src/test/java/com/elioo/healthrecord/
│   ├── ArchitectureTest.java
│   └── vitalsign/
│       ├── application/service/VitalSignServiceTest.java
│       └── adapter/in/controller/VitalSignControllerTest.java
└── src/integrationTest/java/com/elioo/healthrecord/integration/
    ├── AbstractIntegrationTest.java
    ├── LiquibaseMigrationTest.java
    └── vitalsign/VitalSignApiIntegrationTest.java
```

### Root package

`HealthRecordApplication.java`: the `@SpringBootApplication` entry point and nothing else.
No `@ComponentScan` of other roots; shared modules auto-configure themselves (§3).

### core/

Code every slice uses, and no feature logic. In a multi-module repo it lives in `shared/`
instead (§3). Until the shared starters exist, a new project copies it from
`kit/common/src/main/java/{{rootPath}}/core/` and `kit/<stack>/src/main/java/{{rootPath}}/core/`.

| Folder / file | What goes there | Never there |
|---|---|---|
| `core/adapter/in/web/GlobalExceptionHandler.java` | The one `@RestControllerAdvice` for the root package: maps `AppException` and validation errors to `ProblemDetail` inside `ApiResponse` (§8) | A second advice class |
| `core/base/` | `BaseDomain`, `BaseEntity`, `OwnedEntity` markers; `GenericRepository`, `GenericRepositoryCustom`, `BaseRepositoryCustomImpl` (live-row reads, criteria, paging, update by id); `OwnedRepository`, `OwnedRepositoryCustom`, `OwnedRepositoryCustomImpl` (the same, always with the owner); `DynamicCriteriaBuilder` with an allow-list (§9) | `BaseService`, `BaseUseCase`, `BaseController`, a base adapter or port, `updateByFilter` |
| `core/config/` | Spring wiring: `ClockConfig` (the one `Clock`, §5), `AuditingConfig` (§9), `LoggingConfig` (§7), `BaggageConfig`, `HttpClientConfig` (the sized outbound HTTP pool, §9), `PoolSettingsCheck`, `DatabaseAliases`, `PageableConfig` (reactive) or `PageSizeConfig` (servlet) | `@Transactional`; feature beans |
| `core/filters/` | `IWebFilter` (timing headers, MDC, one request line and one response line, §7), `MDCKeys`, `HeaderNames` (string constants, so annotations can use them) | Header values in logs |
| `core/response/` | `ApiResponse` (the one envelope), `ApiMeta`, `ProblemDetail` (RFC 9457), `PaginationMeta` (§8) | A second envelope |
| `core/validation/` | `ErrorCode` (the one catalogue), `constraint/` (custom Bean Validation annotations such as a mobile-number or national-ID check), `rules/`, `validator/` | Re-implemented constraints in a slice |
| `core/util/PiiMasker.java` | The single place personal data is masked for logs (§7) | Local mask helpers |
| `core/util/exception/AppException.java` | The one exception type the code throws (§8) | Other exception types for business errors |
| `core/util/exception/ErrorCodes.java` | `ErrorCodes.of(e)`: what a pass-through log line may say about a failure (§7) | |
| `core/event/` | In-process Spring `ApplicationEvent`s consumed inside this service | Contracts with other services: those are Kafka events through the outbox (§16) |
| `core/messaging/` | Only in a service that publishes or consumes (§16): `OutboxWriter`, the relay, `EventEnvelope`, `ChangeType`, `ViewSql`, the producer and listener configuration and error handler, `MessagingProperties`, the `Republisher` contract | A slice's event types, or a Kafka type used from a slice |
| `core/audit/` | Only in a service that audits (§17), inside the messaging layer: the audit event model (`AuditEvent`, `AuditEventFactory`, `AuditDiff`, `@AuditSecret`, `@AuditSubject`), `AuditOutbox`, `AuditJob`, `AuditConfig`, `AuditStartupCheck` | A slice's audit view, or `AuditOutbox` used outside an `adapter/out/messaging/` class |
| `core/flags/` | Feature flags (§15): the local ff4j snapshot and its refresher, the OpenFeature provider, the route gate, `@Unreleased`, `FeatureSwitches` | A slice reading the flag server, or a flag type in `domain` or `application` |

### A slice

One package per feature, hexagonal inside. Each file's template is under
`templates/common/main/` or the stack's folder (`templates/reactive/main/`,
`templates/servlet/main/`) with the same relative path.

| Path in the slice | Holds | Rules |
|---|---|---|
| `domain/{{Feature}}.java` | The framework-free model, always valid: `create(…)` applies the rule, `restore(…)` rebuilds a stored row, getters only, `toString()` prints the id (§5). No suffix. | `@Getter` only from Lombok; no setter, no public constructor; no Spring, Jakarta, database-driver (R2DBC, JDBC) or adapter type |
| `domain/{{Feature}}Type.java` | The slice's value enums, carrying their data (a unit per type) | No switch statements spread around the slice; a technical enum used everywhere (`ErrorCode`, `SecurityMode`) lives in `core/` instead |
| `application/port/in/{{Feature}}UseCase.java` | The slice's public surface; Javadoc on every method says who calls it and what it guarantees; takes and returns DTOs | The only type another slice may call; never returns a domain object (decided: D16) |
| `application/port/in/dto/request/*RequestDto.java` | Request bodies as records, Bean Validation and `@Schema` on every component: shape only | Rules, including any needing two fields together, go in the domain |
| `application/port/in/dto/response/*ResponseDto.java` | What the API and other slices get, as records; leaves out audit actors and `deleted_at` | A slice another slice resolves by identity also offers a small `*RefDto` record (`PatientRefDto(UUID id)`) |
| `application/port/out/{{Feature}}PersistencePort.java` | Only the operations this slice needs, in domain types | Never an entity in a signature |
| `application/port/out/*ClientPort.java` | What the slice needs from another service, in domain types | |
| `application/service/{{Feature}}Service.java` | Implements the use case: resolves identity, builds through the domain factory, calls the ports, logs every stage (§7) | Orchestrates; the rule's `if` lives in the domain (decided: D6). Never imports an adapter or a web type (decided: D7) |
| `adapter/in/controller/{{Feature}}Controller.java` | HTTP binding (§6) | No business rule |
| `adapter/out/persistence/{{Feature}}PersistenceAdapter.java` | Implements the port; maps domain → entity by getters and entity → domain through `restore(…)`; wraps database errors (§9) | Every read takes the owner: `repository.findLiveByIdAndOwner(id, patientId)` |
| `adapter/out/persistence/entity/{{Feature}}Entity.java` | `@Table(schema, name)`, `BaseEntity` (`Persistable<UUID>`), audited columns, `deleted_at` (§9) | `isNew()` without side effects |
| `adapter/out/persistence/repository/{{Feature}}R2dbcRepository.java` (reactive), `{{Feature}}JdbcRepository.java` (servlet) | `OwnedRepository` (an owned entity) or `GenericRepository` (no owner) plus queries the criteria cannot express | No logging; every hand-written query filters `deleted_at IS NULL` and the owner |
| `adapter/out/persistence/mapper/{{Feature}}EntityMapper.java`, `application/mapper/{{Feature}}ResponseMapper.java` | MapStruct mappers (§9) | → domain only through `restore(…)`/`create(…)` |
| `adapter/out/persistence/repository/{{Feature}}R2dbcRepositoryImpl.java` (reactive), `{{Feature}}JdbcRepositoryImpl.java` (servlet) | The custom fragment, `extends OwnedRepositoryCustomImpl` naming the owner property (or `BaseRepositoryCustomImpl`); the exact `{Name}Impl` name is required or the context does not start | |
| `adapter/out/api/{{Remote}}ClientAdapter.java` | Outbound HTTP: implements a `*ClientPort`; `adapter/out/api/client/` holds the `WebClient` (reactive) or `RestClient` (servlet) calls, `adapter/out/api/dto/` the wire shapes with `toDomain()` (§9) | |
| `adapter/out/messaging/{{Feature}}ChangeAdapter.java`, `{{Feature}}ChangedV1.java` | Only when the slice publishes (§16): the adapter implements `{{Feature}}ChangePort` and writes the event to the outbox in the caller's transaction; the record is the topic's public view (`data`) | A Kafka type; the table's shape in the record |
| `application/port/out/dto/{{Feature}}AuditView.java`, `application/port/out/{{Feature}}AuditPort.java` | Only when the slice audits (§17): the record the trail shows (one `@AuditSubject` `UUID`, `@AuditSecret` on every secret) and the port the use case calls after its write | An entity or a domain object in the view; a secret without `@AuditSecret` |
| `adapter/out/messaging/{{Feature}}AuditAdapter.java` | Only when the slice audits (§17): implements `{{Feature}}AuditPort` and writes the event through `AuditOutbox` in the caller's transaction; the only place that touches `AuditOutbox` | `AuditOutbox` anywhere else; a value in a log line |
| `adapter/in/messaging/{{Source}}ChangeListener.java`, `dto/` | Only when the slice keeps a copy of another service's entity (§16): a listener that reads the record and calls an inbound use case; `dto/` holds this service's copy of the owner's public view | A Kafka listener returning anything but `void`; a call to the database |
| `adapter/in/router/`, `adapter/in/handler/` | Only in a functional repo (§6) | Both styles in one service |
| `config/{{Feature}}SwitchConfig.java` | Only when the slice switches a port between implementations (§15): the one bean from `FeatureSwitches.choose(…)`. A domain policy's variants are plain Java in `domain/`, built here; an outbound choice's variants are `*ClientAdapter` beans and the switch bean is `@Primary` | The one slice class that uses `FeatureSwitches` (elsewhere a slice imports from `core.flags` only `@Unreleased`); one switch per port type; no other wiring of the slice's own |

A sub-slice nests the same layout under its parent: `persona/doctor/discovery/domain/…`.

**Enums.** A value enum of one slice (`VitalSignType`) lives in that slice's `domain/`. A
technical enum every slice uses (`ErrorCode`, `SecurityMode`) lives in `core/`, and moves to the
platform library with it (§3). (decided by the team, 2026-11-19)

**Domain types stay `public`.** Java has no "visible inside this slice only" short of JPMS
modules: the persistence adapter sits in another package of the same slice and must reach the
domain. `ArchitectureTest.slices_share_dtos_not_domain` stops *other* slices from using it.

### src/main/resources

| File | Holds |
|---|---|
| `application.properties` | Shared defaults; every secret and URL comes from an environment variable (§12) |
| `application-{local,dev,staging,prod}.properties` | Profile overrides |
| `logback-spring.xml` | JSON on stdout, one object per line; coloured text under the `local` profile; no file appender (§7) |
| `db/changelog/db.changelog-master.yaml` | The ordered list of changesets (§10) |
| `db/changelog/<verb>-<thing>-table.sql` | One file per change (§10) |

A repo on Flyway keeps `db/migration/V<n>__<description>.sql` instead.

### src/test and src/integrationTest

- `src/test/java/<root>/` mirrors the main tree: a class's unit test sits in the same
  package (`vitalsign/application/service/VitalSignServiceTest.java`).
  `ArchitectureTest.java` sits at the root package. These run without Docker.
- `src/integrationTest/java/<root>/integration/` holds `AbstractIntegrationTest`,
  `LiquibaseMigrationTest`, and one package per slice (`integration/vitalsign/`). These need
  Docker (§11). Resources for it go in `src/integrationTest/resources`.

### Rules

- **Enforced** Package names are lowercase with no separators (`changepassword`, never `change_password` or `changePassword`) (Checkstyle).
- **Enforced** `*Controller` lives only in `adapter.in.controller`, `*UseCase` only in `application.port.in`, `*PersistencePort` only in `application.port.out`, `*PersistenceAdapter` only in `adapter.out.persistence`, `*Entity` only in `adapter.out.persistence.entity`, `*RequestDto`/`*ResponseDto` only in `application/port/in/dto/request|response` (ArchitectureTest).
- **Enforced** `ApiResponse` exists once, in `core.response`; `ErrorCode` exists once, in `core.validation` (ArchitectureTest).
- **Convention** `core/` holds no feature logic; the application class holds nothing but `main`.
- **Convention** Outbound HTTP lives in `adapter/out/api/` with `client/` and `dto/` beneath it.
- **Convention** Unit tests mirror the main package tree under `src/test`; integration tests live under `src/integrationTest/java/<root>/integration/`.
- **Convention** A slice leaves out folders it does not need; sub-slices nest the same layout.
