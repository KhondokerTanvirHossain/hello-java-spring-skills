# templates

One file per kind of file the skill writes, in the elioo style of the guide (`RULES.md`, `guide/`). Copy a file to
the path its own folder shows (relative to `src/main/java/<root>/<feature>/`, or the
resources/test folders named below), then replace every placeholder. A slice takes `common/`
(the files that compile against neither stack) and its stack's folder (`reactive/` or
`servlet/`); the path after that first folder is the one to copy to.

**Status: proven by `scripts/build-sample.sh`**, which fills them with the values in
`tests/sample/values.env`, compiles them and runs their tests on Spring Boot 4.1.3: the reactive
set in controller style and (`--functional`) router style, the servlet set
(`--stack servlet`) in controller style. Where a repo's own code differs (package root, routing style,
migration tool), the repo wins.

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

- Functional repos only: the repo's `RouteNames` holds the slice's path constant. There is no
  handler unit-test template yet; the integration test covers a functional slice.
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
| The list | `listOwn(caller, type)`: the type's records, `PaginationMeta.single(n)` | `listOwn(caller, type, pageable)`: one page, `@PageableDefault` newest first, `PaginationMeta.of(…)`; an unmapped sort property, or a `size` above 100, is 400 `FIELD_INVALID` |
| Repository | `{{Feature}}R2dbcRepository`, a hand-written `@Query` for the list | `{{Feature}}JdbcRepository`; the list through `selectOwnedByCriteria` with the `Pageable` |
| Persistence adapter | maps every error | maps every error but an `AppException`, which passes through; a constraint is the cause of Spring Data JDBC's `DbActionExecutionException` |
| Client adapter | `.timeout(…)` and `CircuitBreakerOperator` | the call on its own virtual thread for at most the timeout, inside `CircuitBreaker.executeSupplier` |
| Controller test | `@WebFluxTest`, `WebTestClient`, `mockJwt()` | `@WebMvcTest`, `MockMvcTester`, `jwt()`; both `@Import` the kit's security chain |
| Integration tests | `WebTestClient`, `DatabaseClient`, `StepVerifier` | `RestTestClient`, `JdbcClient`, AssertJ |
