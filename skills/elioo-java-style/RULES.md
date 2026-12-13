# Rules index

Every rule in the guide, one line each, under its section and file. Read this first; open a
section file only for the how and the examples. Generated from `guide/*.md` by
`scripts/rules-index.py`; `check-skill.sh` fails when it differs. Badges: **Enforced** (a build
check in the source repos), **Enforced (kit)** (a check the kit ships), **Convention** (review).

## §1 Repository shape (`guide/01-repository-shape.md`)

- **Convention** A repo with one service and nothing to share is a single module with a `core/` package; it becomes multi-module only when a second service needs the same code.
- **Convention** Multi-module layout is `shared/<module>/` for infrastructure and `services/<service>/` for deployables, with one root `settings.gradle`, `build.gradle`, `gradle/libs.versions.toml` and `config/checkstyle/`.
- **Convention** `shared/` never depends on `services/`; Gradle refuses only a project cycle, not the dependency itself.
- **Convention** Nothing in `shared/` holds business logic; a retry policy for one partner's API is service code.
- **Convention** A service in a multi-module repo has no copy of `core/`.

## §2 Gradle (`guide/02-gradle.md`)

- **Convention** The root build applies `java`, dependency management, Checkstyle, JaCoCo and Spotless to every module and sets toolchain `JavaLanguageVersion.of(25)`.
- **Convention** Spring Boot's BOM manages library versions; Lombok is declared in `compileOnly`, `annotationProcessor`, `testCompileOnly` and `testAnnotationProcessor`.
- **Convention** Every `JavaCompile` task passes `-parameters`.
- **Convention** Every version the BOM does not manage is in `gradle/libs.versions.toml`; build files reference `libs.*`, never a typed version. (accepted: P4)
- **Convention** Integration tests are a `jvm-test-suite` named `integrationTest` under `src/integrationTest/java`, and `check` depends on it. (accepted: P3)
- **Enforced** JaCoCo verification (line 70%, branch 50%, unit and integration suites together) is part of `check` (§12).
- **Convention** New services use the versions in the kit's catalog: Spring Boot 4.1.3, Gradle 9.9.2 through the wrapper, Java 25. (decided: D15, P34)

## §3 Shared modules (`guide/03-shared-modules.md`)

- **Convention** A shared module registers through `META-INF/spring/…AutoConfiguration.imports`; services never component-scan a shared package.
- **Convention** Every bean in a shared module is `@ConditionalOnMissingBean`, and the module can be switched off with `elioo.<module>.enabled=false`.
- **Convention** A shared module has one `@ConfigurationProperties` class of its own with prefix `elioo.<module>`; a class carried over from the kit keeps its own prefix.
- **Convention** Package root `com.elioo.shared.<module>`; plugins `java-library` and `maven-publish`.
- **Convention** Vendor SDKs are `implementation`, never `api`; `api` is for the module's own types and the starter it wraps.
- **Convention** Internals live in `..internal..`, package-private where possible; services never import them (an ArchUnit rule for this is not yet in any source repo).
- **Convention** No business logic and no secrets in a shared module.
- **Convention** A shared vendor bean is injected only in the service's `adapter/out`, behind the service's own port.
- **Convention** Same repo: `implementation project(':shared:<module>')`; another repo: a pinned version from the team's package registry (GitHub Packages); `includeBuild` for local work on both.
- **Convention** A service changes library behaviour by property, then extension point; replacing a library bean is a dated escape hatch with a ticket. (decided: D3)
- **Convention** A library is published in ten steps: test with `ApplicationContextRunner`, semver, deprecate before removing, BOM, changelog, green build, publish from a CI tag, announce, Renovate bumps, security fixes for the previous major. (decided: D3)
- **Convention** Shared `core-commons` declares `interface ErrorCode`; each service implements it with its own enum; the problem URL is a property, and the one handler covers every controller (§8). (accepted: P12)
- **Convention** Infrastructure is published as shared starters instead of copied between repos. (accepted: P5)

## §4 Package layout, file by file (`guide/04-package-layout.md`)

- **Enforced** Package names are lowercase with no separators (`changepassword`, never `change_password` or `changePassword`) (Checkstyle).
- **Enforced** `*Controller` lives only in `adapter.in.controller`, `*UseCase` only in `application.port.in`, `*PersistencePort` only in `application.port.out`, `*PersistenceAdapter` only in `adapter.out.persistence`, `*Entity` only in `adapter.out.persistence.entity`, `*RequestDto`/`*ResponseDto` only in `application/port/in/dto/request|response` (ArchitectureTest).
- **Enforced** `ApiResponse` exists once, in `core.response`; `ErrorCode` exists once, in `core.validation` (ArchitectureTest).
- **Convention** `core/` holds no feature logic; the application class holds nothing but `main`.
- **Convention** Outbound HTTP lives in `adapter/out/api/` with `client/` and `dto/` beneath it.
- **Convention** Unit tests mirror the main package tree under `src/test`; integration tests live under `src/integrationTest/java/<root>/integration/`.
- **Convention** A slice leaves out folders it does not need; sub-slices nest the same layout.

## §5 Naming and dependency direction (`guide/05-naming-and-dependencies.md`)

- **Enforced** Each suffix lives only in its package (table above) (ArchitectureTest).
- **Enforced** `domain` depends on no Spring, Jakarta, database-driver, MapStruct or `adapter` type (ArchitectureTest).
- **Enforced** `application` depends on no `adapter` (ArchitectureTest).
- **Enforced** `application` depends on no `org.springframework.web` or `org.springframework.http` type (`ArchitectureTest.application_is_free_of_web_types`). (decided: D7)
- **Enforced** `domain` and `application` depend on no `dev.openfeature`, `org.ff4j` or `core.flags` type (`domain_and_application_are_free_of_flags`). (accepted: P41)
- **Enforced** Domain classes have no public setter and no public no-argument constructor (`domain_has_no_public_setters`, `domain_has_no_public_no_arg_constructor`); `domain/` and `dto/` files import no `@Data`, `@Setter` or `@NoArgsConstructor` (`checkstyleDomain`). (decided: D5)
- **Enforced** Every non-static domain field is `final` (`domain_fields_are_final`). (accepted: P22)
- **Enforced** Only `..adapter.out.persistence..` calls a domain `restore(…)` (`domain_restore_only_from_persistence`). (accepted: P22)
- **Enforced** DTOs in `port/in/dto` are records (`dtos_are_records`). (decided: D5)
- **Enforced** No class uses another slice's `domain`; slices share use cases and DTOs (`slices_share_dtos_not_domain`). (decided: D16)
- **Convention** A domain object's `toString()` prints its id only. (decided: D5)
- **Convention** L1 always-valid is mandatory; a rule about the data is a domain method (L2) wherever one exists; L3 is opt-in. (decided: D6)
- **Enforced** [reactive] No blocking call outside tests: `.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()`, except `.block()` in an `adapter/in/messaging/*Listener` (§16) and `.block(Duration)` in an `adapter/in/schedule/*Job` (§19) (Checkstyle; violation fixtures `checkstyle_block_*`).
- **Enforced** [servlet] No `reactor.core.publisher` type (`Mono`, `Flux`) outside `core.config`: blocking is the model (`ArchitectureTest.no_reactor_types_in_application`).
- **Enforced** [servlet] `application` depends on no `jakarta.servlet` type either (`application_is_free_of_web_types`). (decided: D7)
- **Convention** Domain classes carry no suffix; no class carries a version suffix, except an event's payload record, one per topic version (`{{Feature}}ChangedV1`, §16).
- **Convention** Mappers are MapStruct interfaces: `*EntityMapper` in `adapter/out/persistence/mapper`, `*ResponseMapper` in `application/mapper`. (decided: D9)
- **Convention** Another slice is called only through its `*UseCase`.
- **Convention** A use case method keeps the templates' `create`, `listOwn`, `getOwn` unless the slice's story names its own verb for the act; then the method, its `*RequestDto` and the controller or handler method take that verb (`recordOwn`, `RecordVitalSignRequestDto`), one name per act.
- **Convention** Controllers and use cases return DTOs, never domain objects. (decided: D16)
- **Convention** Lombok by layer: `@Getter` on domain classes, none on records, `@Data @NoArgsConstructor @AllArgsConstructor` on entities, `@RequiredArgsConstructor` + `private final` on beans, `@Slf4j` on classes with logic; never field injection. (decided: D5)
- **Convention** Time types by job: `Instant`/`timestamptz` for moments, `LocalDate` for dates, `LocalTime` for times of day, `LocalDateTime` only with a stored `ZoneId`. (decided: D2)
- **Enforced** No no-argument `now()`, `System.currentTimeMillis()`, `Clock.systemUTC()`, `Clock.systemDefaultZone()` or `new Date()` outside `core.response` and `core.config`; time comes from the injected `Clock` (`ArchitectureTest.no_clock_free_now`). (decided: D2, accepted: P16, P29)
- **Convention** Ids are `UUID` in Java.

## §6 Inbound: controllers and functional repos (`guide/06-inbound.md`)

- **Enforced** `*Controller` classes live only in `adapter.in.controller` (ArchitectureTest).
- **Convention** New services and slices use `@RestController`; One style per service, and a functional repo stays functional.
- **Convention** Paths are `/api/v<n>/<service>/<role>/<resource>`; endpoints without a token go under `public`.
- **Convention** No health data or personal data in a URL: not in the path, not in the query string. Ids only; values go in the body. A filter that picks a kind of record (an enum such as `type`) may be a query parameter; values about the person (readings, names, diagnoses, severity) may not. A URL reaches access logs, browser history and, since D17's amendment, stack traces. (accepted: P33)
- **Enforced (kit)** Every request except health, info, API docs and `public` routes needs a caller; in `standard` and `strict` the service verifies the JWT itself (`SecurityIntegrationTest`). (decided: D4)
- **Enforced (kit)** A route under a role segment needs that role; anything else is denied (`SecurityIntegrationTest`: a patient token on a doctor route is 403). (accepted: P20)
- **Enforced (kit)** Roles come from `elioo.security.roles-claim`, a claim name or a dotted path (`realm_access.roles`); a missing path or a non-list value means no roles, never an error; role names match regardless of case, from a token or the trust-gateway roles header (`RolesClaimPathIntegrationTest`, `TrustGatewayModeIntegrationTest`). (decided: D4)
- **Convention** A token's audience names the system, not the service (`JWT_AUDIENCE`); every service of the system checks it. (decided: D4)
- **Enforced (kit)** The service does not start with a route under a role segment `elioo.security.roles` does not list (`RouteRoleCheck`; violation fixture `route_role_not_configured`). (accepted: P20)
- **Convention** Someone else's record is 404, not 403: the owner is in the query, and each endpoint that takes an id has the "another user's id gives 404" test in both directions (the templates carry it). The owner in the query is enforced (§9, P21); answering 404 rather than 403 is not. (decided: D4)
- **Convention** The caller is a `Caller` (controller parameter, or `CallerArgumentResolver.from(request)` in a functional handler), passed to the use case; identity never comes from a path, body or client-set header. (decided: D4)
- **Convention** `elioo.security.mode` is `standard` in production, `strict` where revocation must be immediate, `trust-gateway` only for demos and PoCs. (decided: D4).
- **Convention** Every request body is `@Valid`; every response is an `ApiResponse` inside `ResponseEntity`.
- **Convention** A create endpoint takes `IdempotencyKey` unless its slice states why not; only an endpoint whose result is one resource identified by an id may (a list, a batch or no body is unmarked with its reason). (accepted: P44)
- **Enforced (kit)** A marked endpoint without `Idempotency-Key` is 400 `FIELD_REQUIRED`; a key that is not 1–255 characters of `[A-Za-z0-9_-]` is 400 `FIELD_INVALID`; a `public` controller route that takes `IdempotencyKey` refuses the start, while a reactive functional route is not checked at start and answers 401 at runtime instead (`IdempotencyIntegrationTest`, `IdempotencyRouteCheckTest`). (accepted: P44)
- **Convention** `@Tag`, `@Operation`, `@Parameter` and `@Schema` document every endpoint.
- **Convention** Controllers log at DEBUG only (entry, outcome, `ErrorCodes.of(e)` on failure) and hold no business rule.
- **Enforced (kit)** [servlet] The security chain answers every refusal itself, in the envelope, with reactive's status and code: a path the firewall rejects is 400 `HTTP_400`, never a forward to `/error`; an unreachable issuer or revocation store is 503 `DOWNSTREAM_UNAVAILABLE`, never a rethrown 500; and an anonymous caller is 401 `AUTH_REQUIRED`, never a `Caller` (`SecurityIntegrationTest`, `IssuerDownIntegrationTest`, `StrictModeIntegrationTest`, `CallerArgumentResolverTest`). (decided: D4)
- **Enforced (kit)** [servlet] No functional router: every route is an annotated controller method, the only kind `RouteRoleCheck` reads; a `RouterFunction` bean refuses the start (`RouteRoleCheckTest`; violation fixture `no_functional_router`).
- **Enforced (kit)** A page `size` above 100 answers 400 `FIELD_INVALID` naming `size`, never a silent clamp, whatever form the resolver would read as that number (`+500`, digits of another script); the resolver's own cap of 100 stays as a second net (`PageSizeRuleTest`, `PageSizeIntegrationTest`). (accepted: P39)
- **Convention** [reactive] A functional handler that reads `size` itself calls `PageSizeRule.check` before building its `Pageable`. (accepted: P39)
- **Convention** [reactive] Functional repos: `adapter/in/router` + `adapter/in/handler`, `RouteNames` constants, literal paths before `{variable}` paths, group checks in `.before(…)`, an injected `Validator`, errors through `GlobalExceptionHandler` (signalled, never thrown), docs in `@RouterOperations`.
- **Convention** The auth provider is chosen when a system starts: Keycloak, or Firebase only for a system that accepts its relaxations (C6, C7, C8, C11, C12); one that cannot uses Keycloak. (accepted: P48)
- **Convention** One Keycloak realm serves one system; it is set up with platform/keycloak/apply-overlay.sh and proven with conformance.sh before go-live, and the realm export is the record. (accepted: P48)
- **Convention** A call made for a user forwards that user's token; the one machine identity between services is a trusted internal service's own client-credentials token holding the `internal-service` role, which relays the `userId` it was sent (§7, P42 option b), and with tenancy the one other is a tenant's `api-client` token (§18, P51); work with no user behind it goes through event messaging. (accepted: P48, P42, P51)
- **Convention** No secret (client secret, admin password, service-account key) in git, in overlay.env or in a realm export. (accepted: P48)
- **Convention** A service is reached only through the gateway; no ingress, NodePort or route sends outside traffic to it directly. (accepted: P49)
- **Convention** `x-identity` and `x-roles` are trusted only in `trust-gateway` mode; the gateway never sets them and strips them from every request. (accepted: P49)
- **Convention** With tenancy on, every non-public route the gateway serves belongs to one route group, and each group names one mode: realm, organization or api-client; a request in no group is 404. (accepted: P51)
- **Convention** The gateway takes the tenant only from the introspected token and its copy of the registry; it strips X-Tenant, tenant baggage and X-Subject-Ref from every request, and passes X-Subject-Ref on only on an api-client group from a client token. (accepted: P51)

## §7 Logging (`guide/07-logging.md`)

- **Convention** Levels: INFO for outcomes, WARN where a request is rejected, ERROR where a failure is caught (exception last), DEBUG for everything else.
- **Convention** Every layer logs entry, success and failure as the layer × outcome table says.
- **Convention** [reactive] Every reactive chain keeps `doOnSuccess`/`doOnError`.
- **Convention** A line that passes an error along is DEBUG and logs `ErrorCodes.of(e)`; no code logs `e.getMessage()`.
- **Enforced (kit)** Stack traces keep their class and message in the JSON on stdout, so no error detail is lost (`LogContextIntegrationTest` reads stdout). (D17 amended 2026-11-24, accepted: P43)
- **Convention** An error is logged once, with its exception, where the cause is caught; the handler logs status, code and path without a stack trace. (accepted: P9)
- **Convention** Never log PHI, personal data in clear, tokens, identity-header values, header maps, cached values or whole objects; log ids. (accepted: P11)
- **Convention** No field of a health record is logged except its ids, enums included (`type`, `severity`, `category`); lines carry ids and error codes. (accepted: P32)
- **Convention** `PiiMasker` is the only masker for logs, fully masking by default; response masking is separate. (decided: D17)
- **Convention** The issuer's subject (`sub`, the `userId` on every line and in `created_by`) is an opaque id, never an email, phone number or username; the subject is logged as it is, not hashed. (accepted: P30)
- **Convention** The request filter logs one request line and one response line with header names only, never values. (accepted: P1)
- **Enforced (kit)** [reactive] `traceId`, `Trace-Id` and `userId` reach every line on every thread through Boot's context propagation, and do not leak to the next request (`LogContextIntegrationTest`). (decided: D18)
- **Enforced (kit)** [servlet] `IWebFilter` and `CallerContextFilter` put their MDC keys when the request starts and remove exactly those keys in `finally`; `traceId`, `Trace-Id` and `userId` reach every line of the request and do not leak to the next one, and no span or baggage is left on the request's thread (`IWebFilterTest`, `CallerContextFilterTest`, `LogContextIntegrationTest`). (decided: D18)
- **Convention** [servlet] Work a request hands to another thread (an executor, `CompletableFuture`) does not carry the MDC: keep it on the request's own virtual thread, or copy the MDC into the task and clear it in `finally`.
- **Enforced (kit)** A client's id (`client-request-id`, or `trace-id` without a gateway) is logged only if it is letters, digits and dashes, 64 at most, and is never the trace id. (accepted: P42)
- **Enforced (kit)** Trace-Id (log field and response header) is the W3C trace id continued from traceparent; no trace-id header is sent downstream (LogContextIntegrationTest, PropagationIntegrationTest). (accepted: P42)
- **Enforced (kit)** userId travels as W3C baggage on every outbound call made after authentication (not on a call made inside the security chain, such as the strict-mode revocation check); the token's subject wins over incoming baggage, with one WARN on a mismatch; baggage never authenticates; a trusted service token (`internal-service`) keeps the `userId` it was sent, with no WARN (PropagationIntegrationTest). (accepted: P42)
- **Enforced (kit)** Logs go to stdout, one JSON object per line, with the MDC keys and `service.name`, `service.version` and `deployment.environment`; a message with a newline stays one line (`LogContextIntegrationTest`). (accepted: P43)
- **Convention** No log files: no `LOG_DIR`, no file appender, no log volume; the coloured text form only under the `local` profile; package levels come from the environment. (accepted: P43)
- **Convention** No logging in validators or repository interfaces.
- **Convention** A masking annotation on fields (`@Sensitive`) is not used; whole objects are never logged instead. (rejected: P8)
- **Convention** The gateway logs and records ids and masked paths only: no header values, query strings or bodies; the client IP never in a metric tag or span attribute. (accepted: P49)

## §8 Errors and responses (`guide/08-errors-and-responses.md`)

- **Convention** Business errors are thrown as `AppException(ErrorCode[, detail[, cause]])` only.
- **Enforced** One `ErrorCode` catalogue in `core.validation`, each code with its HTTP status (ArchitectureTest).
- **Convention** Error codes are UPPER_SNAKE_CASE with a domain prefix; messages hold no personal data.
- **Convention** One `GlobalExceptionHandler` per root package; never a second `@RestControllerAdvice`.
- **Convention** The handler logs WARN (4xx) or ERROR (5xx) with status, code and path; no message, no stack trace; only the last-resort handler logs the stack of an exception nothing caught. (accepted: P9)
- **Convention** Exception details carry ids, never personal data; a handler test asserts it. (accepted: P2)
- **Enforced** One `ApiResponse` envelope in `core.response` (ArchitectureTest); errors are an RFC 9457 `ProblemDetail` inside it, with `Content-Type: application/json`. (decided: D1)
- **Enforced (kit)** Spring's own errors keep their status and arrive in the envelope with code `HTTP_<status>`; no error body echoes a submitted value (`ErrorResponseIntegrationTest`). (decided: D1)
- **Enforced (kit)** A constrained handler parameter (`@RequestParam @Min(1) int count`) answers 400 `FIELD_INVALID` naming the parameter as the client sent it, never its value (`ErrorResponseIntegrationTest`). (accepted: P37)
- **Enforced (kit)** The same key with another request is 422 `IDEMPOTENCY_KEY_REUSED`; a key whose first request still runs after 5 s is 409 `IDEMPOTENCY_IN_PROGRESS` (`IdempotencyIntegrationTest`). (accepted: P44)
- **Enforced (kit)** A failure to get a database connection or to start a transaction answers 500 `DATABASE_ERROR`, logged once at ERROR with the exception, whichever layer met it first (`GlobalExceptionHandlerTest`, `DatabaseUnavailableIntegrationTest`). (accepted: P38)
- **Convention** [reactive] Compensation for outside side effects uses `Mono.usingWhen`, never `onErrorResume`.
- **Convention** [servlet] Compensation for an outside side effect is an explicit compensating call in `catch` (the exception rethrown) or `finally`; the failure is never swallowed.
- **Enforced (kit)** [servlet] An error raised in a filter answers in the envelope through `LastResortErrorHandler`, a filter around every other filter, never Boot's error page; a stack trace never reaches a body (`ErrorResponseIntegrationTest`). (decided: D1)

## §9 Persistence (`guide/09-persistence.md`)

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

## §10 Liquibase (`guide/10-liquibase.md`)

- **Convention** Changesets live in `src/main/resources/db/changelog/`, one new SQL file per change, appended to `db.changelog-master.yaml` as an `include` (under tenancy, to the changelog of `tenant/`, `ref/` or `platform/`).
- **Convention** Never edit an applied changeset file; a fix is a new file. One edited after it shipped carries `--validCheckSum:` with its earlier checksum (`ANY`, with a comment, only where a changelog parameter or a kit placeholder makes it differ per database or service), and the schema change the edit made is a new changeset for the databases that applied it (F95). `check-skill.sh changesets` holds the skill's own changesets (kit, platform services, demos; not templates) to this: a changeset under `src/main/resources/` that is changed or gone since the merge base with `origin/main` fails without that line. A changeset that was `runOnChange:true` when applied may change: Liquibase runs it again.
- **Enforced (kit)** `LiquibaseMigrationTest` applies every changeset to an empty Postgres, again as a no-op, and rolls every one back.
- **Enforced** Every changeset file is formatted SQL with a `--changeset` id and a `--rollback` (`check-skill.sh templates` for the skill's own files; the rollback test for a service). (accepted: P13)
- **Convention** No `IF NOT EXISTS` on tables or indexes; only `CREATE SCHEMA IF NOT EXISTS`. (decided: D12)
- **Convention** A role a changeset names through a changelog parameter is always quoted, `GRANT … TO "${runtimeUser}"`, never `TO ${runtimeUser}`: a login name may hold a `-` (`flags-app`, `app_health-record`, §18), which Postgres refuses unquoted. `check-skill.sh platform` refuses an unquoted one in the platform services' changesets; the flags server's `RuntimeUserNameIntegrationTest` applies its changelog for `flags-app`.
- **Convention** Migrations run at startup until a service runs several replicas on Kubernetes; then a job runs them before the deploy: `--elioo.migrate=deploy` as the migrator, with `LIQUIBASE_AT_STARTUP=false` on the app. (decided: D12, accepted: P51)
- **Enforced (kit)** Under tenancy Liquibase never runs at start-up: `spring.liquibase.enabled=true` refuses the start, and the migrator applies `tenant/` to every tenant schema and `ref/` and `platform/` once per database (`TenancyStartupCheck`, `MigrateTenantsIntegrationTest`). (accepted: P51)
- **Convention** Under tenancy a changeset only adds (expand, then contract); a removal ships in a later release, once no running code reads it. (accepted: P51)
- **Convention** Tables are snake_case singular with a named schema (a tenant table names none, §18), a `uuid` primary key (UUIDv7), named foreign keys, NOT NULL audit columns with no default, and `deleted_at` (exceptions: `idempotency_key`, §9; `outbox_event` and `*_view`, §16; a `ref` table, written by an import job, has no audit columns, soft delete or tenant column, §18). (decided: D10, D11)
- **Convention** Indexes for live-row queries are partial: `WHERE deleted_at IS NULL`.
- **Convention** Every rule the domain enforces has a `CHECK` (or other constraint) in the database.
- **Convention** `COMMENT ON` the table and every column; PHI columns are marked.
- **Convention** A Flyway repo keeps Flyway; no Liquibase files are added to it.

## §11 Tests (`guide/11-tests.md`)

- **Convention** Unit tests use `MockitoExtension`, `@Mock` ports and `@InjectMocks`; no Spring context.
- **Convention** One `@Nested` class per method under test; `@DisplayName` on the class, every nested class and every test.
- **Convention** [reactive] Every `Mono`/`Flux` is asserted with `StepVerifier`; values with AssertJ.
- **Convention** Rejections assert the `ErrorCode` and `verify(…, never())` on the port.
- **Convention** Every rule is tested in both directions (accepts what it should, rejects what it should), and both tests are written before the code.
- **Enforced** `ArchitectureTest` runs in every build.
- **Convention** Integration tests extend `AbstractIntegrationTest`: one singleton Postgres container for the whole run, wired in with `@DynamicPropertySource`. (accepted: P3)
- **Convention** [reactive] `AbstractIntegrationTest` gives each test `WebTestClient` and `DatabaseClient`. (accepted: P3)
- **Convention** [servlet] `AbstractIntegrationTest` gives each test `RestTestClient` and `JdbcClient`. (accepted: P3)
- **Convention** [reactive] Controller tests are `@WebFluxTest` with `mockJwt()`, and `@Import` the kit's security chain (`SecurityConfig`, `SecurityErrorWriter`, `CallerWebConfig`, `GlobalExceptionHandler`, `ClockConfig`, `LoggingConfig`): without it they run Boot's default chain.
- **Convention** [servlet] Controller tests are `@WebMvcTest` with `MockMvcTester` and the `jwt()` post-processor, and `@Import` the kit's security chain (`SecurityConfig`, `SecurityErrorWriter`, `CallerWebConfig`, `GlobalExceptionHandler`, `ClockConfig`, `LoggingConfig`): without it they run Boot's default chain.
- **Convention** Cleanup truncates the tables found in `information_schema`, and fails if a schema it cleans does not exist; a schema with no tables yet has nothing to clean. (accepted: P7)
- **Convention** Every database constraint is exercised against real Postgres in an integration test.
- **Convention** Outbound HTTP is stubbed with WireMock, including timeout and open-circuit paths. (accepted: P6)
- **Convention** A port that must stay down in a test is a socket bound to `127.0.0.1` that never listens, held open for the whole test; a port picked free and then closed can be taken by another process.
- **Convention** Tests that call paid or real cloud APIs are gated with `@EnabledIfEnvironmentVariable`.
- **Convention** A regression test is replayed against the old code and its failure names the bug.

## §12 Build and ship (`guide/12-build-and-ship.md`)

- **Enforced** Spotless: import order `java`, `javax`, `jakarta`, `org`, `com`, others; no unused imports; no trailing whitespace; final newline; 4-space indent.
- **Enforced** Checkstyle: no `System.out`/`System.err`, no inline fully-qualified project type, lowercase packages, files ≤ 900 lines, methods ≤ 120 lines, ≤ 13 parameters; limits only go down. Only `build/generated/` is excluded.
- **Enforced** [reactive] Checkstyle: no blocking call in main code (`.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()`), except `.block()` in an `adapter/in/messaging/*Listener` (§16) and `.block(Duration)` in an `adapter/in/schedule/*Job` (§19).
- **Enforced** ArchUnit `ArchitectureTest` runs in every build.
- **Enforced** JaCoCo floor 70% line / 50% branch in `check`, raised over time.
- **Convention** The Sonar quality gate is waited on in CI (`sonar.qualitygate.wait=true`).
- **Convention** The Dockerfile is the fixed one above: wrapper build, cached dependency layer, Boot layers, `USER 10001`, `MaxRAMPercentage=75`, no secrets, no `HEALTHCHECK`. (decided: D14)
- **Convention** `docker-compose.yml` runs Postgres and mock-oauth2-server locally; the service's image under the `app` profile, without the `local` profile, logging JSON on stdout, with no log volume; and the OpenTelemetry Collector (`otel-collector`, configured by `config/otel/collector.yaml`) and the development backend (`grafana/otel-lgtm`) under the `telemetry` profile, both images pinned to an exact version, the app sending to `OTEL_EXPORTER_OTLP_ENDPOINT` and depending on the Collector with `required: false`. (decided: D4, accepted: P43)
- **Convention** GitHub Actions runs `./gradlew clean check` on every push; on `main`, Sonar, then the image to GHCR tagged with the SHA; one deploy at a time.
- **Convention** Every port a compose file publishes binds `127.0.0.1` (`"127.0.0.1:${APP_PORT:-8080}:8080"`), never every interface: the compose files hold local passwords, and the mock issuer gives any caller a token with any role. `check-skill.sh hygiene` refuses a mapping without the address in the skill's own compose files and Markdown samples.
- **Convention** Secrets and URLs come from environment variables; profiles are `local`, `dev`, `staging`, `prod`.
- **Convention** Every endpoint has a request in `rest.http`.

## §13 Adding a slice (`guide/13-adding-a-slice.md`)

- **Convention** A slice is built in this order, tests before the code they test (TDD).
- **Convention** A step the repo does not need is skipped and said so; a step that cannot be done from the repo (route registration elsewhere) is reported, not dropped silently.
- **Enforced** Step 12, `./gradlew build`, runs every gate in §12.

## §15 Feature flags (`guide/15-feature-flags.md`)

- **Enforced** `domain` and `application` read no flag: no `dev.openfeature`, `org.ff4j` or `core.flags` type (`domain_and_application_are_free_of_flags`). (accepted: P41)
- **Convention** A flag is a release or operational decision only: never authorization (the security chain decides who may call), never a contract change (a new version path instead), never a permanent business rule such as a tier. (accepted: P41)
- **Convention** A route's flag is `route.<METHOD>.<pattern>` (the matched mapping's method and pattern; `HEAD` follows `GET`); a switch's is `<spring.application.name>.<name>`, an ff4j property; every flag sits in the ff4j group named after the service. (accepted: P41)
- **Enforced (kit)** Default on: a route with no flag answers normally; only an existing flag switches a released route off (`FeatureGateIntegrationTest`). (accepted: P41)
- **Enforced (kit)** An `@Unreleased` route whose flag is not on for the caller answers exactly as a missing route: 404 `HTTP_404`, the same `OPTIONS`, 405 and `Allow`, only the stock no-route log line; it is never in `/v3/api-docs` (`FeatureGateIntegrationTest`). (accepted: P41)
- **Enforced (kit)** A released route whose flag is off answers 503 `FEATURE_DISABLED`, "Temporarily unavailable", naming neither flag nor route, with one WARN line (flag, pattern, trace id) (`FeatureGateIntegrationTest`). (accepted: P41)
- **Enforced (kit)** The gate runs after the security chain and after mapping: a request without a token is 401 on an unreleased route as on a missing one (`FeatureGateIntegrationTest`); startup refuses a request mapping that is not the gate's (`@EnableWeb…` or an extra mapping bean), an `@Unreleased` mapping identical to a released one, path-variable names aside, and an `@Unreleased` mapping whose route flag a released one names, whatever its params or headers (`FeatureGateWiringTest`). (accepted: P41, P47)
- **Enforced (kit)** [servlet] Startup refuses `spring.mvc.pathmatch.matching-strategy=ant-path-matcher` (`FeatureGateWiringTest`). (accepted: P41)
- **Enforced (kit)** [reactive] A functional route is unreleased by the route attribute `Unreleased.class.getName()` = `true` right after it or on its `.path(…)`/`.nest(…)` group; a marker on an `.add()` of several routes, or an unreleased route whose flag a released one names, refuses startup (`FeatureGateTest`). (accepted: P41, P47)
- **Enforced (kit)** Every flag check is an in-memory lookup on a local ff4j; the refresher runs off the request path, asks for the service's own properties (`?service=`), replaces the snapshot on success and keeps the last good one on failure (a failed properties call still applies the switch-offs the group answers, never a switch-on), with one WARN when failing starts, one INFO on recovery, and the meters `elioo.flags.refresh.failures` and `elioo.flags.refresh.age` (the stack's `*FlagRefresherTest`, `FlagRefreshMetricsTest`). (accepted: P41, F96)
- **Enforced (kit)** ff4j rules run as ff4j defines them, with the caller's id and roles; a permission only narrows; a missing custom strategy class falls back to `enable` with one WARN; a strategy that cannot be configured is off (`FlagEngineTest`). (accepted: P41)
- **Convention** Users are targeted with a whitelist, never a percentage (ponderation is random per request); ff4j's expression, server-filter and office-hour strategies are never subclassed. (accepted: P41)
- **Convention** A switch is one port picked by `FeatureSwitches.choose(…)` in the slice's `config/*SwitchConfig`, one switch per port type: a domain policy's interface and variants are plain Java in `domain/`, built in the `*SwitchConfig` (no `@Primary`); an outbound choice is a `*ClientPort` with one `*ClientAdapter` per variant and a `@Primary` switch bean. Switches are global, never per caller. (accepted: P41)
- **Enforced (kit)** A switch with no flag uses its default; a value that names no variant uses the default, with one WARN per distinct value (`FeatureSwitchesTest`). (accepted: P41)
- **Convention** Tests set flags through OpenFeature's in-memory provider (a switch alone) or the context's `FlagEngine`, reset after each test, never an ff4j server; each variant has its own tests; an `@Unreleased` endpoint is tested off (404 `HTTP_404`) and on. (accepted: P41)
- **Convention** A route flag lives as long as its route: to release, switch the flag on in the console, then remove `@Unreleased` in the next release, and the flag stays as the route's incident switch; a flag is deleted only from the stale list (one deleted while its route exists comes back at the next registration); the losing variant and the switch bean go once one wins; a changed route pattern renames its flag. (accepted: P41, P47)
- **Enforced (kit)** With a register token, a service registers its route flags and switches after start and every `elioo.flags.registration-interval`; a failure logs one WARN with the status only and is retried on the next refresh, never blocking startup, a request or the fetch (the stack's `*FlagRegistrationTest`). (accepted: P47)
- **Convention** Registration is create-only: a missing route flag is created on when released and off when `@Unreleased`, a missing switch on its default; an existing one is never changed, except for new variants and the release rule (a released route whose flag registration created off, untouched by a person, is switched on) (`RegistrarTest` in `platform/flags-server`). (accepted: P47)
- **Convention** The flags server is internal-network only and never routed by the gateway: services reach it by name with their own tokens. (accepted: P47)

## §16 Messaging (`guide/16-messaging.md`)

- **Enforced** Kafka producer types only in `core.messaging`: a data change reaches Kafka only through the outbox (`ArchitectureTest.kafka_producers_only_in_core_messaging`). (accepted: P50)
- **Enforced** Kafka types only in `core.messaging` and `adapter.in.messaging`, and every `@KafkaListener` method returns `void` (`kafka_types_only_in_core_and_inbound_messaging`, `kafka_listeners_return_void`). (accepted: P50)
- **Enforced (kit)** `OutboxWriter` writes only in the caller's transaction.
- **Convention** Every use case that writes a published entity calls its change port after the persistence write, in the same `@Transactional` method, and has a `publishesChangeInSameTransaction` and a rollback test.
- **Enforced (kit)** A `PublishedEntity`'s `version` is incremented by every `update` and `updateOwned` and is never a field key.
- **Convention** Topic `<service>.<entity>.v<n>`, keyed by the entity id (with tenancy `<slug>:<id>`, `EventKey`, and the `tenant-id` header), carrying the full public view (a record per topic version, never the table's shape); a breaking change is a new topic version.
- **Convention** A consumer applies an event only with the version-conditional write (`ViewSql`); `DELETED` keeps a marker; a tombstone deletes only `deleted = true` rows.
- **Convention** Topics are declared in the system's `strimzi/topics/` and never created by a service.
- **Convention** No payload, personal or health data in keys, headers, logs or topic names: log topic, partition, offset, key and event id.
- **Convention** No request/reply over Kafka; a copy never decides what needs the owner's latest state.
- **Enforced** [reactive] `.block()` only in `adapter/in/messaging/*Listener.java`, on the container's thread, and `.block(Duration)` only in `adapter/in/schedule/*Job.java` (§19) (Checkstyle `blockCall` and `blockUnbounded` suppressions, the second for listeners only; violation fixtures `checkstyle_block_outside_listener`, `checkstyle_block_in_job`).
- **Enforced** A `*ViewEntity` lives in `adapter.out.persistence.entity` and is never a `BaseEntity`: a copy has the owner's id and no audit columns (`ArchitectureTest.view_entities_are_copies`). (accepted: P50)
- **Convention** `outbox_event` and `*_view` tables are the stated exceptions to §10's table rules.
- **Enforced (kit)** Transient failures retry forever with the listener paused; others go to `<consumer>.dlt.<source>` after 3 attempts, without the exception-message or stack-trace headers.
- **Enforced (kit)** With tenancy a record without a `tenant-id` slug goes to the dead-letter topic at its first attempt, and every other record is applied in its header's tenant (`TenantMessagingIntegrationTest`: `kafkaMessageWithoutTenantGoesToDlt`, `consumerWritesIntoHeaderTenant`); a record of a `platform.*` topic passes unchanged with no tenant bound (`TenantRecordInterceptorTest`). (accepted: P51)

## §17 Audit and activity (`guide/17-audit-and-activity.md`)

- **Enforced (kit)** Every write of an audited entity calls its audit port after the persistence write in the same transaction; `AuditOutbox` refuses outside a transaction (`AuditOutboxIntegrationTest`). (accepted: P46)
- **Enforced (kit)** `@AuditSecret` components are never recorded, changed or not (`AuditDiffTest`). (accepted: P46)
- **Enforced** Only `adapter/out/messaging/` uses `AuditOutbox` (`audit_outbox_only_in_messaging_adapters`). (accepted: P46)
- **Convention** A sensitive read records a view after it succeeded, never before; a failed read records nothing. (accepted: P46)
- **Convention** An audited update reads its row with `findByIdForUpdate` or `findOwnedForUpdate` first. (accepted: P46)
- **Convention** Every audit view names its data subject with one `@AuditSubject` (a `UUID`), or none when no person is the subject. (accepted: P46)
- **Convention** Each audited use case copies `auditsChangeInSameTransaction`, `auditsSensitiveRead` or `doesNotAuditFailedRead`. (accepted: P46)
- **Convention** Audit values are never logged; logs carry the audit id and entity id only. (accepted: P46)
- **Enforced** In the audit service only two paths remove audit rows, and each leaves a row in the `console` stream: the retention run mode, as the database owner, drops expired partitions and writes a `RETENTION` row; with tenancy on, the removal function removes one tenant's streams whole and writes a `TENANT_STREAMS_REMOVED` row in the caller's transaction, whoever calls it. The runtime user cannot update or delete a row and holds the function only with tenancy on; verify names a removed stream as removed by its command, never intact (`GrantsIntegrationTest`, `TenantRemovalIntegrationTest`, `RetentionIntegrationTest`). (accepted: P46, P51)
- **Convention** With tenancy an audit event carries its tenant (`tenantId`, the `tenant-id` header, the key `<slug>:<entityType>:<entityId>`), and the audit service chains it per (tenant, service) in the stream `<slug>/<topic>:<partition>`. (accepted: P51)

## §18 Tenancy (`guide/18-tenancy.md`)

- **Enforced** Under tenancy a tenant entity names no schema: an `@Table` that names one names `ref` (`TenancyArchitectureTest.tenant_entities_name_no_schema`). (accepted: P51)
- **Enforced** A `ref` entity is never a `BaseEntity` and has no `GenericRepository`: the service never writes `ref` (`TenancyArchitectureTest.ref_entities_are_read_only`). (accepted: P51)
- **Enforced** Under tenancy every public method of an application service is `@Transactional`, `readOnly = true` for a read, even one with no persistence port; a `Republisher`'s `topic()` and `republishAll()` are the exception, the second opening a transaction per page itself (`TenancyArchitectureTest.tenant_use_cases_are_transactional`). (accepted: P51)
- **Enforced (kit)** Every `/api` route is exactly one of a tenant route or a platform route, no `public` route is a tenant route, and every platform pattern matches a route, or the service does not start (`RouteRoleCheck`, `RouteTenancyCheckIntegrationTest`). (accepted: P51)
- **Enforced (kit)** `TenancyStartupCheck` refuses the start, naming each setting: `trust-gateway` mode, `spring.liquibase.enabled=true`, a missing or unknown `elioo.tenancy.platform-database`, an outbox other than `platform.outbox_event`; `elioo.tenancy.internal-issuer-base` without `issuer-base`; `spring.application.name` `platform` or `tenant`, which the platform's own topics (`platform.*`, passed with no tenant check) and the tenant flag overrides (`tenant.<slug>.<feature>`) use (`core/config/ServiceNames`, which `FeatureFlagsConfig` checks too, so a service without tenancy refuses them as well); with `rls`, a platform database or a `platform.` outbox or idempotency table (`TenancyStartupCheckTest`, `ServiceNamesTest`). (accepted: P51)
- **Enforced (kit)** Admission on a tenant route: no tenant or a service token is 401 `AUTH_REQUIRED`, any tenant before the directory has caught up, an unknown or provisioning tenant or one with no placement here is 503 `TENANT_NOT_READY` with `Retry-After: 5`, suspended or offboarding is 403 `TENANT_SUSPENDED`, a mode the tenant does not use is 403 `TENANT_MODE_MISMATCH`, removed is 401 (`TenantAdmissionTest`, `TenantAdmissionIntegrationTest`). (accepted: P51)
- **Enforced (kit)** Every transaction with a tenant starts with the three `SET LOCAL` statements, `_ro` when read-only; without one it stays in `no_tenant` and fails; a tenant change inside a transaction is refused (`TenantTransactionIntegrationTest`). (accepted: P51)
- **Enforced (kit)** The app login holds tenant roles `WITH INHERIT FALSE, SET TRUE` only: another tenant's schema is 42501, `ref` is read-only to it, and the `platform` tables show a tenant its own rows (`DatabaseRolesIntegrationTest`, `PlatformRlsIntegrationTest`). (accepted: P51)
- **Enforced (kit)** A record without a `tenant-id` slug, or for a removed tenant, goes to the dead-letter topic at its first attempt; a record is applied in its header's tenant (`TenantMessagingIntegrationTest`); a record of a `platform.*` topic passes unchanged with no tenant bound (`TenantRecordInterceptorTest`). (accepted: P51)
- **Enforced (kit)** Nothing is applied for a tenant before the directory has caught up: a record of a service topic waits in place (`TENANT_NOT_READY`), its listener never run, and so does one for a tenant the directory does not hold, with `isolation=rls` as with `schema`; admission, realm issuers and the tenant routing answer `TENANT_NOT_READY` until then (`TenantDirectoryCatchUpIntegrationTest`, `RlsIsolationIntegrationTest`, `TenantRecordInterceptorTest`). (accepted: P51)
- **Enforced (kit)** A migrate deploy logs one line per database and per tenant schema and a summary, names a failure by its class, and exits 0, 1 or 2; watch reports every schema on `platform.tenant-migration.v1` (`MigrateTenantsIntegrationTest`, `MigrateWatchIntegrationTest`). (accepted: P51)
- **Convention** The tenant comes from the verified token only; never from a header, path, query, body or baggage. (accepted: P51)
- **Convention** Service tokens call platform routes only; a call to another service's tenant route relays the user's token. (accepted: P51)
- **Convention** A `tenant/` changeset only adds (expand, then contract); a column or table is removed in a later release, once no running code reads it. (accepted: P51)
- **Convention** A `MigrationStep` is safe to run again, and one whose `afterTenantSchema` touches an object shared between schemas serialises itself. (accepted: P51)
- **Convention** Under tenancy every Kafka listener is a `@KafkaListener` on a kit container factory, one record at a time: a hand-built container or a batch listener binds no tenant. (accepted: P51)
- **Convention** With `isolation=schema` a route that takes an `Idempotency-Key` is a tenant route: on a platform route the claim has no tenant transaction and fails. (accepted: P51)
- **Convention** Each database alias states its own `max-pool-size`; a tenant's own database is onboarded with its size (P36). (accepted: P51)
- **Convention** [servlet] Tenant work stays on the request thread, runs on an executor decorated with `ContextPropagatingTaskDecorator`, or the other thread opens `TenantContext` itself: a plain executor runs with no tenant. (accepted: P51)
- **Convention** `elioo.tenancy.isolation=rls` is set in the service's own `tenancy.properties`, never in `application.properties`, with the `isolation=schema only` blocks removed. (accepted: P51)
- **Convention** The migrator runs with `terminationGracePeriodSeconds` of 40 or more, so a watch ends its running migrations and reports. (accepted: P51)

## §19 Analytics (`guide/19-analytics.md`)

- **Enforced (kit)** Only allowlisted tables and columns leave a service; each exists in the changelogs, each table has a primary key and lists it, and infrastructure, ref and platform tables never are (`AnalyticsAllowlistTest`). (accepted: P52)
- **Enforced (kit)** An identifying column leaves only hashed or with a written `reason-identifying` (`identifyingColumnsNeedAReason`).
- **Enforced (kit)** Renaming, dropping or un-hashing an allowlisted column raises the allowlist version in the same change (`renamedOrDroppedColumnNeedsVersionBump`, `unhashingAColumnNeedsAVersionBump`).
- **Enforced (kit)** A changelog never drops, renames or retypes a column the committed lock still publishes: release 1 removes it from the allowlist and raises the version, release 2 drops or retypes it (`changelogDroppingAPublishedColumnNeedsTwoReleases`, `changelogRetypingAPublishedColumnNeedsTwoReleases`).
- **Enforced (kit)** The migrator keeps the publication `analytics_<service>` equal to the allowlist, with column lists; nobody edits it by hand.
- **Convention** Connector configs come only from `render-connector.sh`; no key or password in a rendered config.
- **Enforced** The analytics service accepts each source version it reads and its raw tables cover every copied column, each with a type that holds the source's (`SourcesTest`, `rawCoversEveryCopiedColumn`, `rawTypesHoldTheSourceTypes`).
- **Enforced** [tenancy] Every raw and report table has forced row-level security and the service's login owns none (`everyTableHasForcedRowLevelSecurity`, `appLoginOwnsNothing`).
- **Enforced** The analytics service starts only when `ANALYTICS_MODE` and `ELIOO_TENANCY_ENABLED` agree, both `tenancy`/`true` (with the tenancy layer) or both `single`/`false`; without the tenancy layer, `single` with the switch on starts and `tenancy` never does (`AnalyticsModeCheck`, `AnalyticsModeCheckTest`).
- **Convention** Reports return aggregates or hashed ids; a report reading an identifying column is `sensitive` and audits each read (P46).
- **Convention** The analytics service's `analytics.properties` is last on the one `spring.config.import` line, after `messaging.properties` and `tenancy.properties`, so its relay switch and route split win. (accepted: P52)
