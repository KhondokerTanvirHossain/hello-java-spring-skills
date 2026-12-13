# templates

One file per kind of file the skill writes, in the elioo style of the guide (`RULES.md`, `guide/`). Copy a file to
the path its own folder shows (relative to `src/main/java/<root>/<feature>/`, or the
resources/test folders named below), then replace every placeholder. A slice takes `common/`
(the files that compile against neither stack) and its stack's folder (`reactive/` or
`servlet/`); the path after that first folder is the one to copy to.

**Status: proven by `scripts/build-sample.sh`**, which fills them with the values in
`tests/sample/values.env`, compiles them and runs their tests on Spring Boot 4.1.3: the reactive
set in controller style and (`--functional`) router style, the servlet set
(`--stack servlet`) in controller style, (`--messaging`) the messaging set on both stacks, and
(`--audit`, which implies `--messaging`) the audited slice, (`--tenancy`) the tenancy templates, and
(`--analytics-service`) the analytics service kind.
Where a repo's own code differs (package root, routing style, migration tool), the repo wins.

## Placeholders

| Placeholder | Means | Example |
|---|---|---|
| `{{root}}` | Package root of the service | `com.elioo.meds` |
| `{{rootPath}}` | `{{root}}` as a path | `com/elioo/meds` |
| `{{feature}}` | The slice's package segment: lowercase, no separators | `medicationdose` |
| `{{Feature}}` | Class prefix | `MedicationDose` |
| `{{featureCamel}}` | Variable name | `medicationDose` |
| `{{FEATURE}}` | Error-code prefix, UPPER_SNAKE_CASE | `MEDICATION_DOSE` |
| `{{owner}}` / `{{Owner}}` / `{{ownerCamel}}` / `{{OWNER}}` | The slice that owns each row, reached through its `*UseCase` (package, class, variable, error prefix) | `patient` / `Patient` / `patient` / `PATIENT` |
| `{{owner_table}}` | The owner's table | `patient` |
| `{{Remote}}` | The remote service an outbound adapter calls | `DeviceHub` |
| `{{service}}` | The service's URL segment | `meds` |
| `{{role}}` / `{{ROLE}}` | Who calls the endpoint: the path segment, and the token role it needs (GUIDE §6, accepted: P20) | `patient` / `PATIENT` |
| `{{resource}}` | The resource's URL segment, plural kebab-case | `doses` |
| `{{schema}}` | Database schema | `meds` |
| `{{table}}` | Table name, snake_case, singular | `medication_dose` |
| `{{table-kebab}}` | Table name for file names | `medication-dose` |
| `{{date}}` | The day the changeset is written, in its id | `2026-11-21` |
| `{{Source}}` / `{{source}}` / `{{sourceCamel}}` | Messaging only: the entity whose topic the slice copies (class, package segment, variable) | `Appointment` / `appointment` / `appointment` |
| `{{source_table}}` / `{{source-kebab}}` | Messaging only: the copied entity's name for the view table (`{{source_table}}_view`) and the changeset's file name | `appointment` / `appointment` |
| `{{sourceTopic}}` | Messaging only: the topic the slice copies, `<service>.<entity>.v<n>` | `appointment.appointment.v1` |
| `{{source_service}}` / `{{source_context}}` | Analytics service only: the service whose allowlist is copied, and the context its raw tables are prefixed with (`raw.<context>_<table>`) | `appointment` / `appointment` |
| `{{Application}}` | Analytics service only: the service's `@SpringBootApplication` class, as in `kit/README.md` (the migrate deploy test starts it) | `AnalyticsApplication` |
| `{{Ref}}` / `{{refCamel}}` | Tenancy only: the reference data the slice reads (class, variable) | `DeviceModel` / `deviceModel` |
| `{{ref_table}}` / `{{ref-kebab}}` | Tenancy only: its table in the `ref` schema, and the changeset's file name | `device_model` / `device-model` |

After filling, run `./gradlew spotlessApply` once: imports are listed owner-slice first, which
is the sorted order only when the owner's package sorts before the feature's.

Domain fields are reduced to one example field, `value`, and one type enum. Replace them with
the slice's real fields: one field per column, carried through domain, entity, DTOs,
adapter mapping, changeset and tests. Lines marked `// FILL:` need the slice's own content.

## What the templates expect to exist

- `core/` from `kit/` (or the repo's own): `ApiResponse`, `PaginationMeta.single(n)` (reactive)
  or `PaginationMeta.of(page, size, total)` (servlet),
  `Caller` and the security chain, `AppException`, `ErrorCodes`, `BaseDomain`, `OwnedEntity`,
  `OwnedRepository`, `OwnedRepositoryCustomImpl` (its fragment takes the owner property and the
  auditing beans; accepted: P21),
  `Ids`, `ClockConfig`, `AuditingConfig`, and from `core/idempotency/` `IdempotencyKey` (with its
  resolver, registered by `IdempotencyWebConfig`, which the controller test imports) and
  `IdempotencyPort`, with the kit's `idempotency_key` changeset in the master changelog (GUIDE §6,
  §9, accepted: P44).
- Three codes added to `ErrorCode`: `{{OWNER}}_NOT_FOUND(404, "{{Owner}} not found")`,
  `{{FEATURE}}_NOT_FOUND(404, "{{Feature}} not found")` and
  `{{FEATURE}}_VALUE_INVALID(400, "FILL: the rule in words")`.
- The owning slice's use case has `findByIdentity`, with `record {{Owner}}RefDto(UUID id)` in its
  `application/port/in/dto/response/`: a slice never hands out its domain (GUIDE §4, decided: D16).
  No owning slice, in a new service with no other slices yet (a fresh kit service) and nothing in
  the repo or request saying where the owner lives: do not stop to ask; add a minimal read-only one
  first and report it as a decision. In a repo that has slices, ask where the owner lives, unless
  the repo or request names its home (another service or system): then call it through an
  outbound port and say so (SKILL.md, "Order of work for a slice").

  | Stack | Owner use case | An unknown identity |
  |---|---|---|
  | reactive | `Mono<{{Owner}}RefDto> findByIdentity(String identity)` | empty; the slice's service logs WARN and answers `{{OWNER}}_NOT_FOUND` |
  | servlet | `{{Owner}}RefDto findByIdentity(String identity)` | the owner's service logs WARN and throws `AppException({{OWNER}}_NOT_FOUND)` |

- The audit set (see "Audit" below) additionally expects `core/audit` and `core/messaging` from the
  kit's messaging layer, `elioo.audit.enabled=true` in the service's own `messaging.properties` (its copy
  of the kit file; a line in `application.properties` would lose to it), and `elioo.messaging.enabled=true`
  in force.

- Functional repos only: the repo's `RouteNames` holds the slice's path constant. The handler answers
  a bad request with the controller's codes (`REQUEST_INVALID` for a missing body or a missing or
  unparsable parameter, `FIELD_INVALID` with `Invalid fields: …` naming every invalid field), so the
  one `{{Feature}}ApiIntegrationTest` holds both styles. There is no handler unit-test template yet; the
  integration test covers a functional slice.
- The remote adapter (`{{Remote}}ClientAdapter`) needs what the slice's outbound side provides:
  a `{{Remote}}Client` in `adapter/out/api/client/` (the `WebClient` calls returning `Flux`, or on the
  servlet stack the `RestClient` calls, built from the kit's `RestClient.Builder`, returning a
  `List`), a wire DTO `{{Remote}}{{Feature}}Dto` record with `toDomain()` in
  `adapter/out/api/dto/`, a `{{Remote}}ClientPort` in `application/port/out/`, and a
  `CircuitBreakerRegistry` bean. `tests/sample/fixtures/<stack>/` shows each.

## Files

`<stack>` is `reactive` or `servlet`; a row with one stack exists on that stack only.
No template for feature flags: an `@Unreleased` endpoint or a switch bean follows guide §15, and
`tests/sample/fixtures/<stack>/` shows both.

| Folder | Template | Becomes | Guide |
|---|---|---|---|
| `common` | `main/domain/{{Feature}}.java`, `{{Feature}}Type.java` | `<feature>/domain/` | §4, §5 |
| `<stack>`, `common` | `main/application/port/in/{{Feature}}UseCase.java` (`<stack>`) and `main/application/port/in/dto/request`, `dto/response` (`common`) | `<feature>/application/port/in/` | §4, §6 |
| `<stack>` | `main/application/port/out/{{Feature}}PersistencePort.java` | `<feature>/application/port/out/` | §9 |
| `<stack>` | `main/application/service/{{Feature}}Service.java` | `<feature>/application/service/` | §7, §8 |
| `<stack>` | `main/adapter/in/controller/{{Feature}}Controller.java` | `<feature>/adapter/in/controller/` | §6 |
| `<stack>`, `common` | `main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java` (`<stack>`), `main/adapter/out/persistence/entity/…` (`common`) | `<feature>/adapter/out/persistence/` | §9 |
| `reactive` | `main/adapter/out/persistence/repository/{{Feature}}R2dbcRepository.java`, `{{Feature}}R2dbcRepositoryImpl.java` | `<feature>/adapter/out/persistence/repository/` | §9 |
| `servlet` | `main/adapter/out/persistence/repository/{{Feature}}JdbcRepository.java`, `{{Feature}}JdbcRepositoryImpl.java` | `<feature>/adapter/out/persistence/repository/` | §9 |
| `common` | `main/adapter/out/persistence/mapper/{{Feature}}EntityMapper.java`, `main/application/mapper/{{Feature}}ResponseMapper.java` | `<feature>/adapter/out/persistence/mapper/`, `<feature>/application/mapper/` (MapStruct) | §9 |
| `<stack>` | `main/adapter/out/api/{{Remote}}ClientAdapter.java` | `<feature>/adapter/out/api/` | §9 |
| `reactive` | `functional/adapter/in/router/…`, `functional/adapter/in/handler/…` | Only in a functional repo, instead of the controller | §6 |
| `common` | `resources/db/changelog/create-{{table-kebab}}-table.sql`, `master-include.yaml` | `src/main/resources/db/changelog/` | §10 |
| `common` | `test/adapter/out/persistence/mapper/{{Feature}}EntityMapperTest.java` | `src/test/java/<root>/<feature>/adapter/out/persistence/mapper/` (every field survives a round trip) | §9, §11 |
| `common` | `test/domain/{{Feature}}Test.java` | `src/test/java/<root>/<feature>/domain/` (the rule at its boundaries, both directions) | §5, §11 |
| `<stack>` | `test/application/service/{{Feature}}ServiceTest.java`, `test/adapter/in/controller/{{Feature}}ControllerTest.java` | `src/test/java/<root>/<feature>/…` | §11 |
| `servlet` | `test/adapter/out/api/{{Remote}}ClientAdapterTest.java` | `src/test/java/<root>/<feature>/adapter/out/api/` (WireMock: the whole-call timeout, the open circuit; accepted: P6) | §9, §11 |
| `<stack>` | `integrationTest/{{Feature}}AuditingIntegrationTest.java`, `{{Feature}}PersistenceIntegrationTest.java` | `src/integrationTest/java/<root>/integration/<feature>/` (audit columns both ways; a constraint is CONFLICT without values) | §9, §11 |
| `<stack>` | `integrationTest/{{Feature}}ApiIntegrationTest.java` | `src/integrationTest/java/<root>/integration/<feature>/` | §11 |

Per stack, what the same file holds:

| | `reactive/` | `servlet/` |
|---|---|---|
| Use case, port, service | `Mono`/`Flux`; `create(caller, request, key)` is idempotent, one chain from `claim` to `complete` | plain values: `{{Feature}}ResponseDto`, `Optional<…>`, `Page<…>`; `create(caller, request, key)` is idempotent, `claim` first and `complete` last |
| The list | `listOwn(caller, type)`: the type's live records, newest first, `PaginationMeta.single(n)` | `listOwn(caller, type, pageable)`: one page, `@PageableDefault` newest first, `PaginationMeta.of(…)`; an unmapped sort property, or a `size` above 100, is 400 `FIELD_INVALID` |
| Repository | `{{Feature}}R2dbcRepository`, a hand-written `@Query` for the list | `{{Feature}}JdbcRepository`; the list through `selectOwnedByCriteria` with the `Pageable` |
| Persistence adapter | maps every error but an `AppException`, which passes through, on reads as on the write; a constraint is a `DataIntegrityViolationException` | maps every error but an `AppException`, which passes through; a constraint is the cause of Spring Data JDBC's `DbActionExecutionException` |
| Client adapter | `.timeout(…)` and `CircuitBreakerOperator` | the call on its own virtual thread for at most the timeout, inside `CircuitBreaker.executeSupplier` |
| Controller test | `@WebFluxTest`, `WebTestClient`, `mockJwt()` | `@WebMvcTest`, `MockMvcTester`, `jwt()`; both `@Import` the kit's security chain |
| Integration tests | `WebTestClient`, `DatabaseClient`, `StepVerifier` | `RestTestClient`, `JdbcClient`, AssertJ |

## Messaging

A slice that publishes its changes, or keeps a copy of another service's entity, adds the files
under `templates/{common,<stack>}/messaging/` (GUIDE §16, accepted: P50), copied to the same
destinations as the files above without `messaging/`; `test-resources/…` goes to
`src/test/resources/`. They expect the kit's messaging layer (`kit/{common,<stack>}/messaging/`,
with the outbox changeset in the master changelog) and, to publish, an entity that is a
`PublishedEntity`. Publishing and consuming are independent: a slice takes either half.

| Folder | Template | What it is |
|---|---|---|
| `<stack>` | `main/application/port/out/{{Feature}}ChangePort.java`, `main/adapter/out/messaging/{{Feature}}ChangeAdapter.java` | Publish: the use case calls `changed(…)` after the persistence write; the adapter writes the event to the outbox in that transaction, on the port's `TOPIC` (`{{service}}.{{feature}}.v1`), which a republisher names too |
| `common` | `main/adapter/out/messaging/{{Feature}}ChangedV1.java` | Publish: the topic's public view, the event's `data` (`// FILL:` only what consumers need) |
| `common` | `test/adapter/out/messaging/{{Feature}}ChangedV1ContractTest.java`, `test-resources/contracts/{{service}}.{{feature}}.v1.json` | Publish: the producer writes the checked-in example; a consumer reads it, and an added optional field breaks nothing |
| `<stack>` | `integrationTest/{{Feature}}OutboxIntegrationTest.java` | Publish: a create writes one `CREATED` row; a use case that fails after the write leaves neither row |
| `<stack>` | `main/adapter/in/messaging/{{Source}}ChangeListener.java` | Consume: one record at a time, a plain `void` method (reactive: `.block()`, the one place an unbounded `block()` is allowed); logs ids at DEBUG, never the value |
| `common` | `main/adapter/in/messaging/dto/{{Source}}ChangedV1.java` | Consume: this service's copy of the owner's public view |
| `<stack>`, `common` | `main/application/port/in/Apply{{Source}}ChangeUseCase.java`, `main/application/service/Apply{{Source}}ChangeService.java` (`<stack>`), `main/application/port/in/dto/request/Apply{{Source}}ChangeRequestDto.java` (`common`) | Consume: `DELETED` marks the copy, anything else upserts it, a tombstone removes a marked copy |
| `common` | `main/domain/{{Source}}View.java`, `test/domain/{{Source}}ViewTest.java` | Consume: the copy; `create` refuses a missing id or field and a version below 1 (`FIELD_INVALID`) |
| `<stack>` | `main/application/port/out/{{Source}}ViewPort.java`, `main/adapter/out/persistence/{{Source}}ViewPersistenceAdapter.java` | Consume: version-conditional writes answering whether they changed the copy; a constraint is `CONFLICT` (dead-lettered), any other failure `DATABASE_ERROR` (retried in place) |
| `reactive` | `main/adapter/out/persistence/repository/{{Source}}ViewR2dbcRepository.java`, `…RepositoryCustom.java`, `…RepositoryImpl.java` | Consume: the reads, and the kit's `ViewSql` statements in the `Impl` |
| `servlet` | `main/adapter/out/persistence/repository/{{Source}}ViewJdbcRepository.java`, `…RepositoryCustom.java`, `…RepositoryImpl.java` | The same on JDBC |
| `common` | `main/adapter/out/persistence/entity/{{Source}}ViewEntity.java`, `main/adapter/out/persistence/mapper/{{Source}}ViewEntityMapper.java` | Consume: the `{{source_table}}_view` row, not a `BaseEntity` |
| `common` | `resources/db/changelog/create-{{source-kebab}}-view-table.sql`, `messaging-include.yaml` | Consume: the view table, a stated exception to the table rules (GUIDE §10); its include goes after the slice's own |
| `<stack>` | `test/application/service/Apply{{Source}}ChangeServiceTest.java`, `integrationTest/{{Source}}ChangeListenerIntegrationTest.java` | Consume: newer applied, older ignored, `DELETED` then the tombstone, an unreadable event dead-lettered |

To publish, the slice also edits its own files (`tests/sample/messaging/apply.sh` makes exactly these
edits in the sample):

- the domain gets a `version` field: `create` sets `1L`, `restore` takes it;
- the entity implements `PublishedEntity` too, with `@Column("version") Long version`; the entity
  mapper passes `entity.getVersion()` to `restore`;
- the table gets `version bigint NOT NULL DEFAULT 1` (and its `COMMENT ON COLUMN`);
- the use case injects `{{Feature}}ChangePort` and calls `changed(…, ChangeType.CREATED)` after the
  persistence write and before `complete(…)`: claim, write, publish, complete (accepted: P44), all in
  one transaction; an update or delete through `update`/`updateOwned` publishes `UPDATED` or
  `DELETED` the same way;
- the service test mocks the port and verifies that order; tests that `restore` pass a version.

Republish (`--elioo.messaging.republish=<topic>`) has no template: a slice that publishes writes its
own `Republisher` in `application/service`, naming `{{Feature}}ChangePort.TOPIC` and paging its live
rows `FOR SHARE`, each page its own transaction, read to its end before its events are written
(GUIDE §16).

## Tenancy

A service that serves tenants (`kit/{common,<stack>}/tenancy/`, GUIDE §18, accepted: P51) reads shared reference data from
the `ref` schema. The files under `templates/{common,<stack>}/tenancy/` show how, copied to the same destinations as the
files above without `tenancy/`; `scripts/build-sample.sh --tenancy` is the one render that holds them, and no plain render
holds a `{{Ref}}` file. `resources/db/changelog/ref/ref-include.yaml` goes at the end of
`db/changelog/ref/db.changelog-ref.yaml`, which the kit leaves empty.

| Folder | Template | What it is |
|---|---|---|
| `common` | `main/adapter/out/persistence/entity/{{Ref}}Entity.java` | The `ref.{{ref_table}}` row: a record that names the `ref` schema (the one schema an entity may name), never a `BaseEntity` (ArchUnit `ref_entities_are_read_only`) |
| `common` | `main/application/port/out/dto/{{Ref}}View.java` | What the application reads: a record |
| `common` | `resources/db/changelog/ref/create-{{ref-kebab}}-table.sql`, `ref-include.yaml` | The table, a stated exception to the table rules (GUIDE §10); applied once per database by the migrator, not per tenant |
| `<stack>` | `main/application/port/out/{{Ref}}ReadPort.java`, `main/adapter/out/persistence/{{Ref}}PersistenceAdapter.java` | `findByCode` (reactive: `Mono`), read in the caller's tenant transaction; any failure is `DATABASE_ERROR` |
| `<stack>` | `main/adapter/out/persistence/repository/{{Ref}}{R2dbc\|Jdbc}Repository.java` | A plain Spring Data `Repository`, never a `GenericRepository`: the service does not write `ref` |
| `<stack>` | `integrationTest/{{Ref}}ReadIntegrationTest.java` | A row seeded as `ref_writer` is read in alpha's transaction and is the same row for beta; a write through the application's pool is refused (42501) |

With `elioo.tenancy.isolation=schema` (the default), every slice also edits its own files (GUIDE §18, "A slice under
tenancy"; `tests/sample/tenancy/apply.sh` makes exactly these edits in the sample, after messaging's and audit's). With
`isolation=rls` the slice keeps its schema and none of them applies.

- the entity names no schema, `@Table(name = "{{table}}")` (ArchUnit `tenant_entities_name_no_schema`), and no
  hand-written SQL names one either: the reactive repository's list query reads `FROM {{table}}`, and so does a
  messaging view's repository; a tenant table is found through the tenant transaction's `search_path`;
- every public method of an application service is `@Transactional`, `readOnly = true` for a read (`listOwn`,
  `getOwn`; `create` already is), so it runs in a tenant transaction (ArchUnit `tenant_use_cases_are_transactional`):
  the slice's service, its `Apply{{Source}}ChangeService`, and any other service in `application/service`;
- the changesets move to `db/changelog/tenant/` without the `{{schema}}.` prefix and are included in
  `db/changelog/tenant/db.changelog-tenant.yaml` in dependency order (the owner's table before the slice's), with
  the path `db/changelog/tenant/…`: the layer removes the master changelog (its `REMOVES`) that
  `master-include.yaml` appends to;
- the integration tests seed and read through `testData`, the tests' own connection in alpha's schema, naming no
  schema (the kit's `idempotency_key` and `outbox_event` are `platform.`'s); a test that calls the port or the
  repository directly wraps it with `inDefaultTenant(bean, Type.class)`, so each call runs in alpha's tenant
  transaction.

## Audit

A slice that audits adds the files under `templates/{common,<stack>}/audit/` (GUIDE §17, accepted:
P46), copied to the same destinations as the files above without `audit/`. The template slice is
**not** audited by default: messaging and audit are off by default, so a new service builds without
Kafka, and `scripts/build-sample.sh --audit` (which implies `--messaging`) is the one render that
holds these files. Audit rides the outbox: the slice also takes the messaging layer
(`kit/{common,<stack>}/messaging/`, with the `core/audit` classes in it).

| Folder | Template | What it is |
|---|---|---|
| `common` | `main/application/port/out/dto/{{Feature}}AuditView.java` | The view the trail records: a record, one component per field it may show, the one `@AuditSubject UUID` naming the data subject; annotate every password, token or key component `@AuditSecret` (`// FILL:`) |
| `common` | `main/application/mapper/{{Feature}}AuditViewMapper.java` | Domain → view (MapStruct); an unmapped component fails the compile |
| `<stack>` | `main/application/port/out/{{Feature}}AuditPort.java` | `changed(before, after, action)` and `viewed(view, purpose)`; reactive returns `Mono<Void>` |
| `<stack>` | `main/adapter/out/messaging/{{Feature}}AuditAdapter.java` | Writes the events to the outbox through the kit's `AuditOutbox` (entity type `{{table-kebab}}`, entity id the view's id); the only place that touches `AuditOutbox` (ArchUnit) |
| `<stack>` | `integrationTest/{{Feature}}AuditTrailIntegrationTest.java` | A create writes one `CREATED` row in its transaction and a refused create none; a read by id writes one `VIEWED` row with its purpose and the caller; another owner's id is 404 and writes none |

To audit, the slice also edits its own files (`tests/sample/audit/apply.sh` makes exactly these edits
in the sample, after messaging's):

- the use case injects `{{Feature}}AuditPort` and the view mapper; `create` calls
  `auditPort.changed(null, view(saved), AuditAction.CREATED)` after the persistence write (and after
  the change port's call, when the slice publishes): the write, its event and the trail commit together;
- an update reads the row with the base layer's locking read (`findByIdForUpdate`, `findOwnedForUpdate`)
  first and calls `changed(view(before), view(after), AuditAction.UPDATED)` after its write; a delete
  calls it with `after` null;
- `getOwn` becomes `@Transactional` and calls `viewed(view(found), "VIEW_RECORD")` only after the record
  was found (a sensitive read; drop this call and `@Transactional` when the read is not sensitive);
  a list marked sensitive records one view per distinct subject on the page through `viewedPage`;
- the service test mocks the port, spies the view mapper (`@Spy`, the real MapStruct mapper) and holds
  `createAuditsCreatedAfterSave`,
  `refusedCreateAuditsNothing`, `getOwnAuditsView` and `getOwnOfAnotherOwnerAuditsNothing`;
- `elioo.audit.enabled=true` is set in the service's own `messaging.properties`, the copy of the kit
  file: it is imported by `application.properties`, and an imported file outranks the one that
  imports it, so a line in `application.properties` would be ignored. It is a code decision, never an
  environment switch; `true` without `elioo.messaging.enabled=true` refuses start-up;
- every integration context runs with `elioo.messaging.enabled=true` and the relay off (the base's
  `@TestPropertySource`), because the service refuses to start without messaging; the kit's one test of
  a service with messaging off (`RepublishIntegrationTest.MessagingOff`) cannot run in such a service
  and is disabled; an outbox test that reads `outbox_event` filters on its own topic, as the audit
  events share the table.

Delete the audit port, adapter, view, mapper and `*AuditTrailIntegrationTest`, and the calls above,
when the slice is not audited (§17).

## Analytics service

The design and the rules are GUIDE [§19](../guide/19-analytics.md); `platform/analytics/` is the platform side.

The analytics service kind (GUIDE P52, analytics through CDC) is a service of its own, not a slice: it reads
the raw copies the Debezium sink writes, and serves reports from them. It adds the files under
`templates/{common,<stack>}/analytics/`, copied to the same destinations as the files above without `analytics/`
(`test-resources/…` goes to `src/test/resources/`). It takes the kit alone: no plain slice, no analytics layer of
the kit, and no messaging or tenancy layer unless it serves tenants (below). `scripts/build-sample.sh --analytics-service` renders it, with
`tests/sample/analytics/service.env` laid over `values.env`: `service=analytics`, `schema=analytics`,
`root=com.elioo.analytics`, `feature=appointmentsperdoctorday`, `source_service=appointment` and
`source_context=appointment`.

Its database is `analytics`, with the roles `platform/analytics/compose/init-analytics.sql` creates. Two logins
serve one service: the migrator `migrator_analytics` runs the changelog (it owns the database `analytics` itself, R-8b:
the migrate deploy creates the schemas and Liquibase's tables there and only works on a database its migrator owns, so
the script runs `ALTER DATABASE ... OWNER TO migrator_analytics`; it also owns the schemas `raw` and `report`, the
report tables and the kit's own schema), and the service connects as `app_analytics`, which owns nothing. Spring Boot
already separates the two: `spring.liquibase.user` and `.password` name the migrator, `spring.r2dbc.username` and
`.password` the app (a deploy sets them from `DB_USERNAME`/`DB_PASSWORD` and the migrator's own secret). The changelog
grants the app login what it may touch: `grant-app-on-kit-tables.sql` gives it the kit's idempotency table, and each
raw and report changeset gives it its own tables. The integration tests start Postgres, run that script (kept as
`test-resources/analytics/init-analytics.sql`, equal to the original) and run the changelog as the migrator.

| Folder | Template | What it is |
|---|---|---|
| `common` | `resources/analytics/sources.yaml` | Where the data comes from: per source its context, the allowlist versions it accepts, the copy kept here and the path of the source's published file; per report, the columns it reads |
| `common` | `resources/analytics/allowlists/{{source_service}}.v1.yaml` | The copy of the source's allowlist; `platform/analytics/pull-allowlist.sh` refreshes it |
| `common` | `resources/db/changelog/analytics/*.sql`, `analytics-include.yaml` | The schemas `raw` and `report`, one raw table for every table of the copy and the heartbeat, the report tables, and (Liquibase context `tenancy` only) the tenant column and forced row-level security; the include is appended after the kit's |
| `common` | `resources/analytics.properties` | Joined to the one `spring.config.import` line of `application.properties`: the refresh interval, `spring.liquibase.contexts=${ANALYTICS_MODE:single}` (a migrate deploy honours it) and the roles `analytics-viewer`, `analytics-admin`; with tenancy, `elioo.tenancy.tenant-routes` is the viewer's route and `elioo.tenancy.platform-routes` the admin's |
| `common` | `main/config/AnalyticsModeCheck.java`, `test/config/AnalyticsModeCheckTest.java` | Refuses to start when `ANALYTICS_MODE` and `ELIOO_TENANCY_ENABLED` disagree: `tenancy` with tenancy off would hide every row behind the forced row-level security (empty reports, 200), `single` with tenancy on would fail on the missing tenant column (only where the tenancy layer sets a tenant; without that layer `single` with the switch on starts, and `tenancy` never does); a mode other than `single` or `tenancy` is refused too. A `BeanFactoryPostProcessor` that reads the settings alone, so a start-up with the database down behaves as before; `@NotMigrating`, as a migrate run has no tenancy layer. The test reads the mode through the real `analytics.properties` |
| `common` | `main/domain/AppointmentsPerDoctorDay.java`, `ReportRange.java` | A report row, and the range a request may ask for (366 days at most, both ends included) |
| `common` | `main/application/port/in/dto/response/AppointmentsPerDoctorDayResponseDto.java` | The response row; `tenantId` is in the JSON on the admin route of a tenancy service only |
| `common` | `test/analytics/SourcesTest.java`, `test/domain/ReportRangeTest.java` | `sources.yaml` against its copies, and the range rule at its boundaries |
| `common` | `integrationTest/AnalyticsSchemaIntegrationTest.java` | The roles' limits (the app login cannot write raw or create in raw, report or the kit's schema), the raw columns and their types (each holds what its source column holds: `SOURCE_TYPES`, copied from the source's `allowlist.lock`, FILL), `__ingested_at`, and with the `tenancy` context the forced row-level security |
| `servlet`, `reactive` | `integrationTest/AnalyticsMigrateDeployIntegrationTest.java` | `--elioo.migrate=deploy` as `migrator_analytics` on the database the init script sets up, exit 0 in the contexts `single` (no tenant column, no row-level security) and `tenancy` (forced row-level security), a second deploy changes nothing, and a database anyone else owns exits 1 |
| `common` | `resources/db/changelog/analytics/grant-app-on-kit-tables.sql` | What the app login may touch in the kit's own schema (`USAGE`, and the idempotency table); first in the include |
| `reactive` | `main/application/port/in/AppointmentsPerDoctorDayUseCase.java`, `RefreshReportUseCase.java` | The report's two reads (viewer, admin) and the refresh |
| `reactive` | `main/application/port/out/AppointmentsPerDoctorDayPersistencePort.java` | `find(tenantScope, range, doctorId)` and `refreshIncrementally(now)`; the scope is a slug, `"*"`, or null without tenancy |
| `reactive` | `main/application/service/AppointmentsPerDoctorDayService.java`, `RefreshReportService.java` | The scope rules, decided by `elioo.tenancy.enabled` (default false): a viewer reads `caller.tenantId()` (none: `AUTH_FORBIDDEN`, WARN); an admin reads the named tenant or `"*"`; null without tenancy. The refresh is timed and counted (`elioo.analytics.report.refresh.duration`, `.failures`, tag `report`) |
| `reactive` | `main/adapter/in/controller/AppointmentsPerDoctorDayController.java` | `GET /api/v1/<service>/analytics-viewer/appointments-per-doctor-day` and `…/analytics-admin/…`: `from`, `to`, optional `doctorId`, admin only `tenantId` |
| `reactive` | `main/adapter/in/schedule/ReportRefreshJob.java` | `@Scheduled` by `elioo.analytics.refresh-interval` (first run one interval after the start); waits for the refresh on a bounded-elastic thread, with `block(Duration)` (`elioo.analytics.refresh-timeout-seconds` plus ten seconds). The one `block(Duration)` outside a messaging listener; the kit's Checkstyle suppresses `blockCall` for `adapter/in/schedule/*Job.java`, but not `blockUnbounded`, so an unbounded `block()` there fails the build. It carries `@EnableScheduling`, and `@NotMigrating` as `RawLagGauge` does on both stacks: a migrate run schedules neither (GUIDE §10). It holds one scheduler thread while it waits, so `analytics.properties` sets `spring.task.scheduling.pool.size=2` and the gauge's poll is `fixedRate` |
| `reactive` | `main/adapter/out/persistence/AppointmentsPerDoctorDayPersistenceAdapter.java`, `repository/AppointmentsPerDoctorDayR2dbcRepository.java` and `Impl` | A transaction round every read (and, with a scope, `set_config('app.tenant', $1, true)` as its first statement) and the refresh, which runs at read committed. The refresh is R12's steps in one transaction, over temporary tables. It is bounded by `elioo.analytics.refresh-timeout-seconds` (default 120) twice: the run is cancelled in the application, and a local `statement_timeout` ends the statement the server is running (cancelling alone would leave the rollback waiting behind it). With tenancy the first statement sets `app.tenant = '*'` (R11) and every table but `refresh_state` is keyed by `tenant_id` first. No connection, or a driver error whose SQLSTATE says the server or connection is gone, is `DOWNSTREAM_UNAVAILABLE`; any other failure `DATABASE_ERROR` (one package-private helper, `DatabaseFailures`, decides, for this adapter and the tenant removal's) |
| `reactive` | `main/adapter/out/persistence/RawLagGauge.java` | `elioo.analytics.raw.lag` (seconds; tags `source`, `database`), polled `fixedRate` every `elioo.analytics.raw-lag-interval` (default 30 s) without blocking, with a 10 s bound; with tenancy the read runs under `app.tenant = '*'`. `@NotMigrating` on the class: a migrate run polls nothing (GUIDE §10) |
| `reactive` | `test/application/service/*ServiceTest.java`, `test/adapter/in/controller/AppointmentsPerDoctorDayControllerTest.java`, `test/adapter/out/persistence/DatabaseFailuresTest.java` | The scope rules both ways, the order, the metrics, the routes' binding and roles, and which SQLSTATEs are the database away |
| `reactive` | `integrationTest/AppointmentsPerDoctorDayRefreshIntegrationTest.java`, `…ApiIntegrationTest.java`, `RawLagGaugeIntegrationTest.java`, `AnalyticsSchedulingIntegrationTest.java`, `AbstractAnalyticsIntegrationTest.java`, `RawRows.java` | The refresh and the routes on a real Postgres, the app as `app_analytics`, raw rows written as `sink_analytics` writes them (`RawRows`: with tenancy each row carries the default caller's tenant, `forTenant` another's). `concurrentRefreshRunsOnce` holds the advisory lock on a second connection; `failedRefreshKeepsLastGoodTable` makes a trigger on `report.refresh_state` fail the run after the source rows and the report were written; the scheduling test holds a refresh in the database and shows the gauge still updates and the held run ends at the timeout |
| `reactive` | `tenancy/…` (tenancy only; `build-sample.sh` lays it down without the `tenancy/` prefix) | `adapter/in/messaging/TenantRemovedListener.java` (`platform.tenant.v1`, group `analytics-tenant-removal`; `status == "removed"` calls `RemoveTenantDataUseCase.remove(slug)`, every other status is skipped; `@ConditionalOnProperty("elioo.tenancy.enabled")`), `RemoveTenantDataService`, `TenantDataPersistencePort`, the adapter and `TenantDataR2dbcRepository`/`Impl`: one transaction, `set_config('app.tenant', slug, true)` first so row-level security bounds the deletes (R19), then a `DELETE` from every base table of `raw` and `report` that has a `tenant_id` (listed from `information_schema.columns` joined to `information_schema.tables`, `BASE TABLE` only, so a view over them is never deleted from; identifiers checked and quoted); idempotent, so a replay of the topic is harmless. Tests: `RemoveTenantDataServiceTest`, `TenantRemovedListenerTest`, `AnalyticsRowLevelSecurityIntegrationTest` (a viewer of one tenant gets no row of another, no tenant is refused, an admin sees every tenant or one, and R18: no tenant pools, routing factory, tenant transaction manager or migrate plan, the relay off), `TenantRemovedIntegrationTest` (the second tenant is `north-clinic`, a slug with a dash that the test directory knows; a view in `raw` with a `tenant_id` does not stop the removal) |
| `servlet` | `main/application/port/in/…`, `port/out/…`, `service/…` (the same files) | Plain values: `List<AppointmentsPerDoctorDayResponseDto>`, `List<AppointmentsPerDoctorDay>`, `int refresh()` and `int refreshIncrementally(now)`; the scope and metric rules are the reactive ones |
| `servlet` | `main/adapter/in/controller/AppointmentsPerDoctorDayController.java` | The same two routes, with plain return types (the request runs on its own virtual thread) |
| `servlet` | `main/adapter/in/schedule/ReportRefreshJob.java` | `@Scheduled` by `elioo.analytics.refresh-interval`; calls `refresh()` directly, with no `block()` and no suppression. The refresh is `fixedDelay`, which Spring's `SimpleAsyncTaskScheduler` runs on its one scheduler thread, so `RawLagGauge`'s poll is `fixedRate` (a new virtual thread per run) and a long refresh never delays it; the refresh's transaction timeout bounds the thread. It carries `@EnableScheduling` and `@NotMigrating`, as the reactive job does: a migrate run schedules nothing (GUIDE §10) |
| `servlet` | `main/adapter/out/persistence/AppointmentsPerDoctorDayPersistenceAdapter.java`, `repository/AppointmentsPerDoctorDayJdbcRepository.java` and `Impl` | `JdbcClient` SQL. Each method opens its `@Transactional`; with a scope, `set_config('app.tenant', ?, true)` is the first statement. The refresh runs at read committed (the advisory lock is the first statement, after only the `app.tenant` setting with tenancy, so no snapshot of raw is taken before it) and has a transaction timeout, `elioo.analytics.refresh-timeout-seconds` (default 120), which Spring passes to every statement as its query timeout. With tenancy the first statement sets `app.tenant = '*'` (R11) and every table but `refresh_state` is keyed by `tenant_id` first. No connection, or a driver error whose SQLSTATE says the server or connection is gone (as on the reactive stack: not every `DataAccessResourceFailureException`, which also covers a program limit and a server-side system error), is `DOWNSTREAM_UNAVAILABLE`, any other failure (a trigger's `RAISE`, a statement the server cancelled) `DATABASE_ERROR`; one package-private helper, `DatabaseFailures`, decides, for this adapter and the tenant removal's |
| `servlet` | `main/adapter/out/persistence/RawLagGauge.java` | The same gauge on `JdbcClient`, polled `fixedRate` every `elioo.analytics.raw-lag-interval` (default 30 s) with a 10 s query timeout, so it never waits behind the refresh; with tenancy the read runs in a transaction under `app.tenant = '*'`. `@NotMigrating` on the class, as on the reactive gauge |
| `servlet` | the tests, as the reactive ones | `RestTestClient`, `JdbcClient` and AssertJ. `concurrentRefreshRunsOnce` holds the advisory lock on a second connection; `failedRefreshKeepsLastGoodTable` makes a trigger on `report.refresh_state` (added by the migrator) fail the run after the source rows and the report were written |
| `servlet` | `tenancy/…` (tenancy only; `build-sample.sh` lays it down without the `tenancy/` prefix) | The reactive tenancy files in the servlet forms: `TenantRemovedListener` (a plain `void` method; `int remove(slug)`), `RemoveTenantDataService`, `TenantDataPersistencePort`, the adapter and `TenantDataJdbcRepository`/`Impl` (one `@Transactional` method: `set_config('app.tenant', ?, true)` first, the refresh's advisory lock, a `DELETE` per base table of `raw` and `report` with a `tenant_id`, views skipped). Tests: `RemoveTenantDataServiceTest`, `TenantRemovedListenerTest`, `AnalyticsRowLevelSecurityIntegrationTest`, `TenantRemovedIntegrationTest`, as the reactive ones (the second tenant is `north-clinic`, a slug with a dash that the test directory knows); R18 asserts no tenant pools, routing `DataSource`, tenant transaction manager or migrate plan |

A raw table is written by the sink through `raw_owner`, so the migrator hands each table over inside its changeset:
Postgres lets a role take a table only when it has `CREATE` on the schema, so the changeset grants that, changes the
owner and takes it back.

The kit's tests need these changes in a rendered analytics service (`scripts/build-sample.sh --analytics-service` makes
them), because they would run the changelog as a superuser and the service as the same one, on a database without the roles:

1. Delete the kit's `src/integrationTest/java/.../integration/LiquibaseMigrationTest.java`. `AnalyticsSchemaIntegrationTest` replaces it: it runs the changelog as the migrator, with a rollback of every changeset. Delete `integration/base/` and `integration/idempotency/` too (both stacks): their tests create and drop probe tables in the service's schema, which the app login may not do. Delete `integration/migrate/` as well: its deploy test runs the changelog as the container's superuser, where the roles do not exist.
2. Copy `platform/analytics/compose/init-analytics.sql` (byte-identical to the `test-resources` copy) to `src/integrationTest/resources/analytics/init-analytics.sql`, and in the kit's `AbstractIntegrationTest` add `.withInitScript("analytics/init-analytics.sql")` to the Postgres container, after `.withPassword("test")`. The script creates the roles before the changelog runs.
3. In the same base (with tenancy also in `TestTenancy.prepare`, below), register `app_analytics` for `spring.r2dbc.username` and `.password` (servlet: `spring.datasource.username` and `.password`) and `migrator_analytics` for `spring.liquibase.user` and `.password` (both passwords equal the login names; the servlet base has no liquibase entries yet, so add them), and add `"elioo.analytics.refresh-interval=PT24H"` to its `@TestPropertySource`, so no cached test context refreshes the report behind a test.
4. Make the `elioo.security.roles` line of `application.properties` list both roles, `analytics-viewer,analytics-admin`: the base reads the service's roles from that file, not from `analytics.properties`.

With tenancy (`--analytics-service --tenancy`, R18: identity only) the harness also lays down the kit's messaging layer
(the tenant-removed listener consumes Kafka; the service publishes nothing, so `analytics.properties` turns the outbox relay off,
`elioo.messaging.relay.enabled=${MESSAGING_RELAY_ENABLED:false}`: `app_analytics` has no grant on the kit's outbox table and the relay would fail every round) and its tenancy layer in the rls mode, and the Liquibase context defaults to
`tenancy`. It deletes the layer's tests that bootstrap databases and logins of their own (they reset the passwords of
`app_analytics` and `migrator_analytics`, the names they give the service's logins), the messaging tests that create probe
tables (`RepublishIntegrationTest`, `ListenerIntegrationTest`, `ListenerErrorsIntegrationTest`), and does not copy the
init script twice (the tenancy build already reads `src/test/resources`).

A tenancy analytics service needs `MESSAGING_ENABLED=true` for tenant removal (R19) to run: the tenant-removed listener is part of the messaging layer, and with messaging off no tenant's data is ever removed. Offboarding has one more duty outside this service: stop or drain the analytics source connector for that tenant's data before the registry emits `removed`. A change the connector delivers after the removal would write raw rows again, and `removed` does not fire a second time (the topic is compacted, so the record is read again only on a replay), so those rows would stay until the next removal.

With tenancy, Liquibase does not run at start-up (`tenancy.properties` sets `spring.liquibase.enabled=false`): the kit's
`TestTenancy.prepare` applies the master changelog once per run, over a connection it opens itself. The kit's copy uses the
container's superuser, so the schemas `raw` and `report` would belong to it and `migrator_analytics` would have no `USAGE`
on `report`. The harness patches that connection to `migrator_analytics` (step 3 above, for the one place the tenancy render
runs the changelog); a service that copies the same change keeps the test schema owned as in production.
