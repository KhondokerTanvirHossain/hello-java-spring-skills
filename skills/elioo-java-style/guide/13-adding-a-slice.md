## 13. Adding a slice

TDD order. Each step names the template it starts from (`templates/`) and the section with
its rules.

1. Create the package tree (§4), leaving out folders the slice does not need.
2. Write the domain class first, framework-free and always valid (`create(…)` applies the rule,
   `restore(…)`, getters only), with its test at the rule's boundaries
   (`main/domain/{{Feature}}.java`, `{{Feature}}Type.java`, `test/domain/{{Feature}}Test.java`; §5).
3. Add `{{Feature}}UseCase` in `application/port/in`, with the request and response DTOs
   beside it (`…/port/in/…`; §4, §6). The template's `create` and `Create{{Feature}}RequestDto` take
   the story's own verb when it has one (`recordOwn`, `RecordVitalSignRequestDto`), here and in
   every later step; otherwise they stay (§5).
4. Write failing tests for the service: both directions of every rule
   (`test/application/service/{{Feature}}ServiceTest.java`; §11). Run them and watch them fail.
5. Make `{{Feature}}Service` implement the use case, with logs per §7 and errors per §8, until
   the tests pass.
6. Add `{{Feature}}PersistencePort` in domain types (§9).
7. Add the persistence adapter, entity, repository and its `{Name}Impl` fragment (§9).
8. Add the Liquibase changeset as a new file plus an `include` (§10); in a Flyway repo, the
   next `V<n>__<description>.sql`.
9. Add `{{Feature}}Controller` returning `ApiResponse<…ResponseDto>` (§6), with its
   controller test (§11); in a functional repo, the router and handler.
10. Add the integration test against real Postgres, run in Postgres Testcontainers (never a
    shared or local database), including every new constraint, the audit columns, and
    "another user's id gives 404" in both directions (§11, §6), and a request in `rest.http` (§12).
11. Register a new protected route wherever the system guards routes (the edge's route
    permissions, the identity provider's roles). Each is its own explicit step; say so if it
    cannot be done from this repo.
12. Run `./gradlew build`. If ArchUnit or Checkstyle refuses, the code moves, not the rule.

Each step's template is in `templates/common/` or the stack's folder (`templates/reactive/`,
`templates/servlet/`); what differs per stack is below.

### Reactive

- The use case, port and service return `Mono`/`Flux`; the owner slice's use case answers
  `Mono<{{Owner}}RefDto> findByIdentity(String identity)`, empty for an unknown caller.
- Step 7's repository is `{{Feature}}R2dbcRepository` with its `{{Feature}}R2dbcRepositoryImpl`.
- Step 9 in a functional repo: the router and handler instead of the controller (§6).

### Servlet

- Steps 3 to 6 use plain return types: `{{Feature}}ResponseDto`, `Optional<{{Feature}}>` for a read
  that may miss, `Page<…>` for a list. A list takes Spring Data's `Pageable`, so the caller pages
  and sorts. The owner slice's use case answers `{{Owner}}RefDto findByIdentity(String identity)` and
  refuses an unknown caller with `{{OWNER}}_NOT_FOUND` itself.
- Step 4's tests assert values with AssertJ and rejections with `assertThatThrownBy(…)` (§11).
- Step 7's repository is `{{Feature}}JdbcRepository` with its `{{Feature}}JdbcRepositoryImpl`; the
  list reads one page with `selectOwnedByCriteria(owner, criteria, pageable)` and counts with
  `countOwnedByCriteria`, and the base layer refuses a sort property the entity does not map (§9).
- Step 9's controller returns `ResponseEntity<ApiResponse<…>>`, with `@PageableDefault` on the list
  and `PaginationMeta.of(page, size, total)` in the envelope. Its `@WebMvcTest` imports the kit's
  security chain (§11). Never a functional router: the service refuses to start with one (§6).
- An outbound call: `{{Remote}}ClientAdapter` over a client built from the kit's
  `RestClient.Builder`, with its own whole-call timeout and circuit breaker, and its WireMock test
  `{{Remote}}ClientAdapterTest` (§9, §11).
- Step 10 adds `GET …?sort=nope,asc` answering 400 `FIELD_INVALID`, and runs on `RestTestClient` and
  `JdbcClient`.
- Step 12's integration tests start the app, so `PoolSettingsCheck` and `RouteRoleCheck` run too:
  a pool left at its default or a route under an unlisted role fails the build (§6, §9).

### Rules

- **Convention** A slice is built in this order, tests before the code they test (TDD).
- **Convention** A step the repo does not need is skipped and said so; a step that cannot be done from the repo (route registration elsewhere) is reported, not dropped silently.
- **Enforced** Step 12, `./gradlew build`, runs every gate in §12.
