# templates

One file per kind of file the skill writes, in the elioo style of the guide (`RULES.md`, `guide/`). Copy a file to
the path its own folder shows (relative to `src/main/java/<root>/<feature>/`, or the
resources/test folders named below), then replace every placeholder. A slice takes `common/`
(the files that compile against neither stack) and its stack's folder (`reactive/`); the path
after that first folder is the one to copy to.

**Status: proven by `scripts/build-sample.sh`**, which fills them with the values in
`tests/sample/values.env`, compiles them and runs their tests on Spring Boot 4.1.3, in controller style and
(`--functional`) router style. Where a repo's own code differs (package root, routing style,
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

- `core/` from `kit/` (or the repo's own): `ApiResponse`, `PaginationMeta.single(n)`,
  `Caller` and the security chain, `AppException`, `ErrorCodes`, `BaseDomain`, `OwnedEntity`,
  `OwnedRepository`, `OwnedRepositoryCustomImpl` (its fragment takes the owner property and the
  auditing beans; accepted: P21),
  `Ids`, `ClockConfig`, `AuditingConfig`.
- Three codes added to `ErrorCode`: `{{OWNER}}_NOT_FOUND(404, "{{Owner}} not found")`,
  `{{FEATURE}}_NOT_FOUND(404, "{{Feature}} not found")` and
  `{{FEATURE}}_VALUE_INVALID(400, "FILL: the rule in words")`.
- The owning slice's use case has `Mono<{{Owner}}RefDto> findByIdentity(String identity)`, with
  `record {{Owner}}RefDto(UUID id)` in its `application/port/in/dto/response/`: a slice never
  hands out its domain (GUIDE §4, decided: D16).
- Functional repos only: the repo's `RouteNames` holds the slice's path constant. There is no
  handler unit-test template yet; the integration test covers a functional slice.
- The remote adapter (`{{Remote}}ClientAdapter`) needs what the slice's outbound side provides:
  a `{{Remote}}Client` (the `WebClient` calls) in `adapter/out/api/client/`, a wire DTO
  `{{Remote}}{{Feature}}Dto` record with `toDomain()` in `adapter/out/api/dto/`, a
  `{{Remote}}ClientPort` in `application/port/out/`, and a `CircuitBreakerRegistry` bean.
  `tests/sample/fixtures/reactive/` shows each.

## Files

| Template | Becomes | Guide |
|---|---|---|
| `common/main/domain/{{Feature}}.java`, `{{Feature}}Type.java` | `<feature>/domain/` | §4, §5 |
| `reactive/main/application/port/in/{{Feature}}UseCase.java` and `common/main/application/port/in/dto/request`, `dto/response` | `<feature>/application/port/in/` | §4, §6 |
| `reactive/main/application/port/out/{{Feature}}PersistencePort.java` | `<feature>/application/port/out/` | §9 |
| `reactive/main/application/service/{{Feature}}Service.java` | `<feature>/application/service/` | §7, §8 |
| `reactive/main/adapter/in/controller/{{Feature}}Controller.java` | `<feature>/adapter/in/controller/` | §6 |
| `reactive/main/adapter/out/persistence/…`, `common/main/adapter/out/persistence/entity/…` | `<feature>/adapter/out/persistence/` | §9 |
| `common/main/adapter/out/persistence/mapper/{{Feature}}EntityMapper.java`, `common/main/application/mapper/{{Feature}}ResponseMapper.java` | `<feature>/adapter/out/persistence/mapper/`, `<feature>/application/mapper/` (MapStruct) | §9 |
| `reactive/main/adapter/out/api/{{Remote}}ClientAdapter.java` | `<feature>/adapter/out/api/` | §9 |
| `reactive/functional/adapter/in/router/…`, `reactive/functional/adapter/in/handler/…` | Only in a functional repo, instead of the controller | §6 |
| `common/resources/db/changelog/create-{{table-kebab}}-table.sql`, `master-include.yaml` | `src/main/resources/db/changelog/` | §10 |
| `common/test/adapter/out/persistence/mapper/{{Feature}}EntityMapperTest.java` | `src/test/java/<root>/<feature>/adapter/out/persistence/mapper/` (every field survives a round trip) | §9, §11 |
| `common/test/domain/{{Feature}}Test.java` | `src/test/java/<root>/<feature>/domain/` (the rule at its boundaries, both directions) | §5, §11 |
| `reactive/test/…` | `src/test/java/<root>/<feature>/…` | §11 |
| `reactive/integrationTest/{{Feature}}AuditingIntegrationTest.java`, `{{Feature}}PersistenceIntegrationTest.java` | `src/integrationTest/java/<root>/integration/<feature>/` (audit columns both ways; a constraint is CONFLICT without values) | §9, §11 |
| `reactive/integrationTest/{{Feature}}ApiIntegrationTest.java` | `src/integrationTest/java/<root>/integration/<feature>/` | §11 |
