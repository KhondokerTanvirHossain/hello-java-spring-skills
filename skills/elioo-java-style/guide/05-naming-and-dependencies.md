## 5. Naming and dependency direction

The suffix of a class decides its package; the package says what it is.

| Suffix | Lives only in | Is |
|---|---|---|
| `*Controller` | `adapter/in/controller` | `@RestController`: HTTP binding, `@Valid`, takes the `Caller` (§6), wraps in `ApiResponse` |
| `*UseCase` | `application/port/in` | The slice's public surface: the only thing another slice may call |
| `*RequestDto` / `*ResponseDto` | `application/port/in/dto/{request,response}` | Wire shapes, as records; Bean Validation on requests; a response is mapped by the slice's `*ResponseMapper` (§9) |
| `*Service` | `application/service` | Implements the use case; business rules live here and in the domain |
| `*PersistencePort` / `*ClientPort` | `application/port/out` | What the service needs from outside, in domain types only |
| `*PersistenceAdapter` | `adapter/out/persistence` | Implements the port; maps entity ↔ domain; wraps database errors in `AppException(DATABASE_ERROR)` |
| `*ClientAdapter` | `adapter/out/api` | Outbound HTTP; `WebClient` (reactive) or `RestClient` (servlet) in `client/`, wire DTOs in `dto/` |
| `*Entity` | `adapter/out/persistence/entity` | `@Table`, `Persistable<UUID>`, `isNew()` = `createdAt == null` |
| `*R2dbcRepository` + `*R2dbcRepositoryImpl` (reactive), `*JdbcRepository` + `*JdbcRepositoryImpl` (servlet) | `adapter/out/persistence/repository` | `OwnedRepository` or `GenericRepository` plus a fragment named exactly `{Name}Impl` |
| `*Router` / `*Handler` | `adapter/in/router` / `adapter/in/handler` | Functional repos only (§6) |
| `*EntityMapper` | `adapter/out/persistence/mapper` | MapStruct interface: domain → entity, and entity → domain through `restore(…)` (§9) |
| `*ResponseMapper` | `application/mapper` | MapStruct interface: domain → response DTO (§9) |
| no suffix | `domain` | The framework-free model: `VitalSign`, not `VitalSignDomain` |
| `*Config` / `*Util` | `core/config`, or `<slice>/config/` for a `*SwitchConfig` only (§15) / `core/util` | Spring configuration / static helpers |

Method names on a use case say who acts on what: `recordOwn`, `listOwn`, `findForDoctor`.
A slice made from the templates (§13) starts with `create(caller, request, key)`, `listOwn` and `getOwn`,
and the request record `Create{{Feature}}RequestDto`. Keep `create` when the slice's story has no verb of
its own for the act. When it has one (a reading is recorded, an appointment booked, a prescription
issued), the use case method takes that verb, with `Own` when callers act on their own records, and the
request record, the controller or handler method and the tests' names follow it in the same change: the
worked VitalSign slice in this guide records a reading, so it has `recordOwn` and
`RecordVitalSignRequestDto`. One name per act in a slice, never both. The domain's `create(…)` factory
(below) keeps its name either way. The layer edits in `templates/README.md` (messaging, audit, tenancy)
name the template's `create`; they apply to the renamed method unchanged.
Constants are `UPPER_SNAKE_CASE`; error codes are domain-prefixed (`VITAL_SIGN_VALUE_INVALID`).

### Never

- A version suffix on a class (`…V2`). The package or the path says the version. The one
  exception is an event's payload record, one per topic version (`{{Feature}}ChangedV1` in
  `adapter/out/messaging/`, its copy `{{Source}}ChangedV1` in `adapter/in/messaging/dto/`, §16).
- A mapper outside the two places above, or a hand-written mapping MapStruct could write.
  ModelMapper is not used: it maps by reflection at run time, so a dropped field is silent.
- Package names with `_` or capitals.

### Dependency direction

```
adapter/in ──▶ application/port/in ◀── application/service ──▶ application/port/out ◀── adapter/out
                                              │
                                              ▼
                                           domain
```

- `domain` imports no Spring, Jakarta, database-driver (R2DBC, JDBC), MapStruct or adapter type.
- `application` imports no `adapter`.
- Another slice is reached through its `*UseCase` only, never its service, adapter, entity
  or repository.
- Controllers return DTOs, never domain objects.
- Shared vendor types stay in `adapter/out` (§3).

### Lombok and types

Data classes follow their layer (decided: D5):

| Layer | Shape | Lombok | Why |
|---|---|---|---|
| `domain/` | `final` class, private constructor, `create(…)` that applies the rule and `restore(…)` for stored rows, getters only, `toString()` prints the id | `@Getter` only | Always valid: nothing can change it after its rule ran; no half-built object; `log.info("{}", obj)` cannot print health data |
| `dto/` (request, response, wire) | `record` | none | Immutable in a reactive chain; Jackson, Bean Validation and springdoc read records |
| `entity/` | mutable class with setters | `@Data @NoArgsConstructor @AllArgsConstructor` | Spring Data needs it; it never leaves the adapter |
| beans | `@RequiredArgsConstructor` with `private final` fields | `@RequiredArgsConstructor`, `@Slf4j` | Constructor injection; never field injection |

```java
@Getter
public final class VitalSign implements BaseDomain {

    private final UUID id;
    private final UUID patientId;
    private final VitalSignType type;
    private final BigDecimal value;
    // audit fields …

    private VitalSign(…) { … }

    public static VitalSign create(UUID patientId, VitalSignType type, BigDecimal value) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(type, "type");
        if (!isAllowed(type, value)) {
            throw new AppException(ErrorCode.VITAL_SIGN_VALUE_INVALID);
        }
        return new VitalSign(Ids.newId(), patientId, type, value, …);
    }

    /** A stored row, rebuilt by the persistence adapter: no rule check (the row passed it when written). */
    public static VitalSign restore(UUID id, UUID patientId, VitalSignType type, BigDecimal value, …) { … }

    @Override
    public String toString() {
        return "VitalSign[id=" + id + "]";
    }
}
```

Lombok annotations leave no trace in bytecode, so the build checks their **effect** and their
**import**, separately:

| Check | Tool | Catches |
|---|---|---|
| `domain_has_no_public_setters` | ArchUnit | a setter from any source: Lombok, hand-written, generated |
| `domain_has_no_public_no_arg_constructor` | ArchUnit | a half-built object |
| `domain_fields_are_final` | ArchUnit | a field that could change after the rule ran |
| `domain_restore_only_from_persistence` | ArchUnit | `restore(…)` called anywhere but the persistence adapter: a way around the rule |
| `dtos_are_records` | ArchUnit | a DTO in `port/in/dto` that is not a record |
| `checkstyleDomain` (`config/checkstyle/domain-checkstyle.xml`) | Checkstyle on `domain/` and `dto/` | the `@Data`, `@Setter` or `@NoArgsConstructor` import itself |

A record also prints every component in `toString()`. A record that holds personal data is
logged by its id, never whole.

**`create` and `restore`.** `create(…)` is for new data: it applies the rule and makes a new id.
`restore(…)` is for a row read back from the database: it keeps the stored id and audit fields
and does not re-check the rule, because the row passed it when it was written, and a rule made
stricter later must not stop old rows from loading. `restore` has to be `public` (the mapper is in
another package), so ArchUnit allows its callers only in `..adapter.out.persistence..` (accepted:
P22). A domain method that changes something returns a new object through the rule; fields are
`final`. `restore` keeps one parameter per column, the five audit fields included (P31 rejected):
a table too wide for the 13-parameter cap is reported, never fitted by dropping a column.

**How rich is the domain?** (decided: D6)

| Level | Means | Required |
|---|---|---|
| L1 always valid | factory applies the rule; no setters; no half-built object | always; the build checks it |
| L2 behaviour | a rule about the data is a method on the domain (`create`, `discontinue()`, `canBeEditedBy(caller)`), not an `if` in the service | wherever such a rule exists; checked in review, not by the build |
| L3 full DDD | aggregates, domain events, value objects for every field | opt-in, when a slice's rules call for it |

The service orchestrates: resolve, build through the factory, save, map. Validation is split:
shape (required, format, range) on the request record with Bean Validation; the rule in the
domain.

Ids are `UUID` in Java from the domain outward.

`ArchitectureTest` (kit: `kit/<stack>/src/test/java/{{rootPath}}/ArchitectureTest.java`, one per
stack, the shared rules under the same names) checks the layer and suffix rules on every build.

### Time

Java does not rank the time types; each answers a different question. Pick by what the value
means (decided: D2):

| You are storing | Java type | Postgres | Example |
|---|---|---|---|
| A moment: created, measured, taken, expires | `Instant` | `timestamptz` | `2026-11-21T08:20:00Z` |
| A calendar date: date of birth, a due date | `LocalDate` | `date` | `1990-04-12` |
| A time of day: a clinic opens, a dose is due | `LocalTime` | `time` | `08:00` |
| A wall-clock appointment in a named place | `LocalDateTime` **plus** a `ZoneId` column | `timestamp` + `text` | `2026-12-01T10:30` + `Asia/Dhaka` |

- A date of birth is never an `Instant`: converted across zones it moves by a day.
- A `LocalDateTime` alone is a reading with no zone: a laptop on Dhaka time and a container on
  UTC write values six hours apart for the same moment. It is stored only with its `ZoneId`.
- JSON carries ISO-8601; an `Instant` is written as `…Z`. A local zone is used only to format
  for people, at the very edge.
- "Now" comes from the `Clock` bean (`core/config/ClockConfig`, `Clock.systemUTC()`): code
  calls `Instant.now(clock)`, and a unit test passes `Clock.fixed(...)` to hit a rule's exact
  boundary in both directions. Durations use `System.nanoTime()`.

```java
@Service
@RequiredArgsConstructor
public class VitalSignService implements VitalSignUseCase {

    private final PatientUseCase patientUseCase;
    private final VitalSignPersistencePort vitalSignPersistencePort;
    private final Clock clock;

    // … Instant.now(clock) for a moment the business decides: the deleted_at of a soft delete
    // (§9), a rule's cut-off. Never for the audit columns: Spring Data fills created_at and
    // updated_at, and an entity whose createdAt is set is not new, so its save is an UPDATE (§9).
}

// The test
service = new VitalSignService(patientUseCase, vitalSignPersistencePort,
        Clock.fixed(Instant.parse("2026-11-21T08:00:00Z"), ZoneOffset.UTC));
```

`ArchitectureTest.no_clock_free_now` fails the build on the no-argument `now()` of `Instant`,
`LocalDateTime`, `LocalDate`, `LocalTime`, `OffsetDateTime` or `ZonedDateTime`, and on
`System.currentTimeMillis()`, and on `Clock.systemUTC()`, `Clock.systemDefaultZone()` and
`new Date()` (accepted: P29), anywhere outside `core.response` (the envelope's display timestamp
is not a rule) and `core.config` (which builds the one `Clock` bean). `Ids.newId()` reads the wall
clock for its UUIDv7 on purpose: 74 of its bits are random, so a test asserts its version and
order, never its value.

### Reactive

Reactive end to end: `Mono`/`Flux` from controller to repository. Never `.block()` (or
`.blockFirst()`, `.blockLast()`) outside tests; Checkstyle fails the build on it. There are two exceptions: `.block()` in a
`*Listener` class of `adapter/in/messaging/`, on the Kafka container's own thread (§16), and
`.block(Duration)` in a `*Job` class of `adapter/in/schedule/`, the analytics report refresh on its own
scheduler thread (§19).

### Servlet

Blocking is the model. Each request runs on its own virtual thread
(`spring.threads.virtual.enabled=true`), so controllers, use cases, ports and repositories take
and return plain values (`VitalSignResponseDto`, `List<…>`, `Optional<…>`), and a blocking call is
just a call: the reactive Checkstyle rule against `.block()` is not in the servlet kit.

`Mono` and `Flux` stay out of servlet application code: a `Mono` in a service either hides a
blocking call or is a result nobody subscribes to. `ArchitectureTest.no_reactor_types_in_application`
fails the build on any `reactor.core.publisher` type outside `core.config`, where the HTTP client is
wired on Reactor Netty (§9). On this stack `application_is_free_of_web_types` also refuses
`jakarta.servlet` types, and `domain_is_free_of_framework_types` refuses JDBC (`java.sql`,
`javax.sql`) where the reactive one refuses R2DBC.

### Rules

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
