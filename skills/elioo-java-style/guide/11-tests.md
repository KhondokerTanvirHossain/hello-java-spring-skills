## 11. Tests

Mocks for logic, real Postgres for anything with a constraint. Tests are written first
(§13).

### Kinds of test

| Kind | Where | Tools | Runs in |
|---|---|---|---|
| Unit: service | `src/test/java/<root>/<slice>/application/service/*ServiceTest` | `MockitoExtension`, `@Mock` ports, `@InjectMocks`, AssertJ, `ArgumentCaptor`; `StepVerifier` for a `Mono`/`Flux` | `./gradlew test` (no Docker) |
| Unit: controller | `src/test/java/<root>/<slice>/adapter/in/controller/*ControllerTest` | The real security chain and error handler, a mock JWT, a mocked use case; asserts status and envelope (`@WebFluxTest` or `@WebMvcTest`, below) | `test` |
| Architecture | `src/test/java/<root>/ArchitectureTest` | ArchUnit: layers, suffix → package | `test` |
| Integration | `src/integrationTest/java/<root>/integration/<slice>/*ApiIntegrationTest` | `AbstractIntegrationTest`: one Postgres container for the whole run, the stack's HTTP test client and database client (below) | `integrationTest`, part of `check` (needs Docker) |
| Schema | `src/integrationTest/java/<root>/integration/LiquibaseMigrationTest` | Applies the changelog to an empty Postgres, asserts the schema, applies it again as a no-op | `integrationTest` |
| Outbound HTTP | `*ClientAdapterTest` (the servlet template's, a unit test on the kit's HTTP client) or integration tests | WireMock on a dynamic port; base URL injected (`@DynamicPropertySource` in an integration test); stubs in `*WireMockStubs`; the timeout and open-circuit paths (accepted: P6) | `test` or `integrationTest` |
| Paid or real cloud APIs | anywhere | `@EnabledIfEnvironmentVariable(named = "RUN_EXTERNAL_TESTS", matches = "true")` | by hand only |

### Shape of every test class

- `@DisplayName("VitalSignService")` on the class; one `@Nested` class per method under
  test, `@DisplayName("recordOwn()")`; `@DisplayName` in plain words on every test.
- Constants at the top (`IDENTITY`, `PATIENT_ID`) and small `stub…()` and
  builder helpers.
- Values are asserted with AssertJ; every `Mono`/`Flux` (reactive) with `StepVerifier`; a thrown
  error (servlet) with `assertThatThrownBy`.
- Unhappy paths assert the `ErrorCode` and `verify(port, never())` on what must not happen.
- `ArgumentCaptor` checks what the service passed to a port.
- `// Given`, `// When & Then` comments mark the parts when a test has more than a few lines.
- Never mutate a mock's argument inside `thenAnswer`; build a new object.

The service test per stack is under `### Reactive` and `### Servlet` below. Templates:
`templates/<stack>/test/application/service/{{Feature}}ServiceTest.java`,
`templates/<stack>/test/adapter/in/controller/{{Feature}}ControllerTest.java`.

### Integration tests

`AbstractIntegrationTest` (kit) is the base of every integration test:

- `@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "server.address=127.0.0.1")`, the
  stack's HTTP test client (`@AutoConfigureWebTestClient` or `@AutoConfigureRestTestClient`),
  `@ActiveProfiles({"test", "integration"})`, and `@Import` of test configs that replace outside
  services (identity provider, notification sender).
  - Every listener a test opens binds to loopback: the server through `server.address`, WireMock
    with `bindAddress("127.0.0.1")`, and a socket a test opens itself on
    `InetAddress.getLoopbackAddress()` (a port that must stay down is held this way and never
    listens; see the Rules below). On the wildcard address, port 0 can be a port another
    process already holds on 127.0.0.1, and the test's requests then reach that process. A
    separate management port needs `management.server.address: 127.0.0.1` as well.
- One `PostgreSQLContainer` started once in a static block and shared by every subclass
  (singleton), wired in with `@DynamicPropertySource`.
- `@BeforeEach` cleanup asserts the schema exists, reads its base tables from
  `information_schema` and truncates them all with `CASCADE`, through a JDBC connection of its own
  as the container's superuser (with tenancy, once per tenant schema), never the app's pool. A
  table added by a later changeset is cleaned without anyone remembering it, and a misspelt schema
  fails instead of sweeping nothing. An existing schema with no tables (a new project before its
  first slice) has nothing to clean.

```java
@BeforeEach
void cleanDatabase() throws SQLException {
    try (Connection superuser = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
            POSTGRES.getPassword())) {
        List<String> tables = new ArrayList<>();
        for (String schema : TestTenancy.schemasToClean(SCHEMA)) {
            assertThat(count(superuser, "SELECT count(*) FROM information_schema.schemata WHERE schema_name = ?", schema))
                    .as("schema " + schema + " exists").isEqualTo(1L);
            // … add each base table of the schema (information_schema.tables, not databasechangelog*) as schema.table
        }
        if (tables.isEmpty()) {
            return;
        }
        try (Statement truncate = superuser.createStatement()) {
            truncate.execute("TRUNCATE " + String.join(", ", tables) + " CASCADE");
        }
    }
}
```

An integration test checks the status, the envelope, the row in the table, and every
database constraint on its own (insert past the service and assert the constraint's name in
the error). The cleanup is the same on both stacks; the constraint test per stack is under
`### Reactive` and `### Servlet` below.

Template: `templates/<stack>/integrationTest/{{Feature}}ApiIntegrationTest.java`.
Kit: `kit/common/src/integrationTest/java/{{rootPath}}/integration/`, and the stack's
`kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/`.

### Guards that must fail for the right reason

- **A regression test is replayed against the old code** before it counts. It must fail
  there, and its failure message must name the bug (`expected: VITAL_SIGN_VALUE_INVALID
  but was: …`), not a `NullPointerException` in the test's own setup.
- **For a rule with two directions** (accept X, still reject Y), write both tests before the
  implementation. A one-directional fix passes the safe case and hides the dangerous one.
- **A path with a database constraint is tested on real Postgres**, never only with a mock:
  a mock cannot fail the way the database fails.
- **A check derived from the system** (tables from `information_schema`) guards itself
  against a vacuous result: the cleanup asserts each schema it reads exists.
- **Match the field, not the document**: assert on `$.error.code`, not on a substring of the
  whole body.

### Reactive

- `AbstractIntegrationTest` has `WebTestClient` and `DatabaseClient`; the container is wired in for
  both R2DBC and Liquibase's JDBC URL.
- Controller tests: `@WebFluxTest` with `mockJwt()` (§6) and `@Import` of the kit's security chain,
  error handler and the beans they need, as the template does.

```java
@ExtendWith(MockitoExtension.class)
@DisplayName("VitalSignService")
class VitalSignServiceTest {

    private static final Caller CALLER = new Caller("user-a", Set.of());
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");

    /** The port is mocked, so the key needs no fingerprint: the service only hands it on. */
    private static final IdempotencyKey KEY =
            IdempotencyKey.of(CALLER.userId(), "key-1", "POST", "/patient/vitals", Map.of(), null);

    @Mock private PatientUseCase patientUseCase;
    @Mock private VitalSignPersistencePort vitalSignPersistencePort;
    @Mock private IdempotencyPort idempotencyPort;
    @Spy private VitalSignResponseMapper responseMapper = Mappers.getMapper(VitalSignResponseMapper.class);
    @InjectMocks private VitalSignService service;

    private void stubKeyIsFree() {
        when(idempotencyPort.claim(KEY)).thenReturn(Mono.just(new Claim.Claimed()));
    }

    private void stubPatientResolves() {
        when(patientUseCase.findByIdentity(CALLER.userId()))
                .thenReturn(Mono.just(new PatientRefDto(PATIENT_ID)));   // the owner slice's DTO, never its domain
    }

    @Nested
    @DisplayName("recordOwn()")
    class RecordOwn {

        // Both directions of the value rule, written before the code:
        @Test
        @DisplayName("refuses a value of zero and never touches the port")
        void refusesInvalidValue() {
            stubKeyIsFree();
            stubPatientResolves();

            // request(value) builds a RecordVitalSignRequestDto
            StepVerifier.create(service.recordOwn(CALLER, request("0"), KEY))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.VITAL_SIGN_VALUE_INVALID))
                    .verify();

            verify(vitalSignPersistencePort, never()).create(any());
            verify(idempotencyPort, never()).complete(any(), anyString(), any(), anyInt());
        }

        @Test
        @DisplayName("persists a valid value for the caller's patient")
        void persistsValidValue() { … }

        @Test
        @DisplayName("errors PATIENT_NOT_FOUND and never touches the port when the patient is unknown")
        void unknownPatient() { … }
    }
}
```

```java
@Test
@DisplayName("the CHECK constraint refuses a value of zero, even past the service")
void databaseRefusesNonPositiveValue() {
    UUID patientId = givenPatient("PT123456789");

    StepVerifier.create(databaseClient.sql("""
                    INSERT INTO health_record.vital_sign (id, patient_id, type, value,
                                                          created_by, created_at, updated_by, updated_at)
                    VALUES (:id, :p, 'PULSE', 0, 'test', now(), 'test', now())
                    """)
                    .bind("id", UUID.randomUUID())
                    .bind("p", patientId)
                    .then())
            .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("vital_sign_value_chk"))
            .verify();
}
```

Kit: `kit/reactive/src/integrationTest/java/{{rootPath}}/integration/`.

### Servlet

Same kinds, same shape and the same cases as on the reactive stack; the values are plain, so
nothing needs `StepVerifier`.

- **Service tests** call the service and assert its return value with AssertJ; a rejection with
  `assertThatThrownBy(…)` and its `ErrorCode`, then `verify(port, never())`.
- **Controller tests** are `@WebMvcTest` with `MockMvcTester`, the caller a mock JWT through the
  `jwt()` post-processor (`spring-boot-starter-security-test`). `@WebMvcTest` loads controllers,
  advice, filters and MVC configurers only, so the kit's security chain is imported by hand:
  `@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class,
  GlobalExceptionHandler.class, ClockConfig.class, LoggingConfig.class})` (`ClockConfig` and
  `LoggingConfig` for the kit's request filter and error writers), plus `IdempotencyWebConfig` when the
  test reaches a marked create route, which then sends `Idempotency-Key` (§6), with
  `spring.security.oauth2.resourceserver.jwt.audiences` set and a `@MockitoBean JwtDecoder`. Without
  the import the test runs Boot's default chain and proves nothing about the service's: no
  role rule, no envelope on a refusal.
- **Integration tests** extend `AbstractIntegrationTest`: `RestTestClient` on the random port and
  `JdbcClient` for the rows; the container is the app's one JDBC `DataSource`, Liquibase's too.
- **Outbound adapters** (`{{Remote}}ClientAdapterTest`): WireMock behind the kit's
  `RestClient.Builder`, the adapter built with a short timeout and a small circuit breaker. A reply
  that trickles in past the adapter's timeout fails at the timeout, though no gap between reads
  reaches the pool's response timeout; after failed calls the circuit opens and the next call
  never reaches WireMock; each failure is `DOWNSTREAM_UNAVAILABLE`, logged once at ERROR with its
  exception.

```java
@ExtendWith(MockitoExtension.class)
@DisplayName("VitalSignService")
class VitalSignServiceTest {

    private static final Caller CALLER = new Caller("user-a", Set.of());
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");

    /** The port is mocked, so the key needs no fingerprint: the service only hands it on. */
    private static final IdempotencyKey KEY =
            IdempotencyKey.of(CALLER.userId(), "key-1", "POST", "/patient/vitals", Map.of(), null);

    @Mock private PatientUseCase patientUseCase;
    @Mock private VitalSignPersistencePort vitalSignPersistencePort;
    @Mock private IdempotencyPort idempotencyPort;
    @Spy private VitalSignResponseMapper responseMapper = Mappers.getMapper(VitalSignResponseMapper.class);
    @InjectMocks private VitalSignService service;

    @Nested
    @DisplayName("recordOwn()")
    class RecordOwn {

        @Test
        @DisplayName("refuses a value of zero and never touches the port")
        void refusesInvalidValue() {
            when(idempotencyPort.claim(KEY)).thenReturn(new Claim.Claimed());
            when(patientUseCase.findByIdentity(CALLER.userId()))
                    .thenReturn(new PatientRefDto(PATIENT_ID));   // plain: no Mono to unwrap

            // request(value) builds a RecordVitalSignRequestDto
            assertThatThrownBy(() -> service.recordOwn(CALLER, request("0"), KEY))
                    .isInstanceOf(AppException.class)
                    .satisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.VITAL_SIGN_VALUE_INVALID));

            verify(vitalSignPersistencePort, never()).create(any());
            verify(idempotencyPort, never()).complete(any(), anyString(), any(), anyInt());
        }
    }
}
```

```java
@WebMvcTest(controllers = VitalSignController.class,
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class, IdempotencyWebConfig.class})
class VitalSignControllerTest {

    @Autowired private MockMvcTester mvc;
    @MockitoBean private VitalSignUseCase useCase;
    @MockitoBean private JwtDecoder jwtDecoder;

    @Test
    @DisplayName("a body that breaks its shape is 400 FIELD_INVALID and never reaches the use case")
    void invalidBodyIs400() {
        MvcTestResult result = mvc.post().uri("/api/v2/health-record/patient/vitals")
                .with(jwt().jwt(token -> token.subject("user-a")).authorities(new SimpleGrantedAuthority("ROLE_PATIENT")))
                .header(IdempotencyKey.HEADER, "0b7c6f1e-8d2a-4c11-9f3e-5a6b7c8d9e0f")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        { "type": "PULSE", "value": -1 }
                        """)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(result).bodyJson().extractingPath("$.error.code").isEqualTo("FIELD_INVALID");
        verify(useCase, never()).recordOwn(any(), any(), any());
    }
}
```

The constraint, past the service:

```java
@Test
@DisplayName("the CHECK constraint refuses a value of zero, even past the service")
void databaseRefusesNonPositiveValue() {
    UUID patientId = givenPatient("PT123456789");

    assertThatThrownBy(() -> jdbcClient.sql("""
                    INSERT INTO health_record.vital_sign (id, patient_id, type, value,
                                                          created_by, created_at, updated_by, updated_at)
                    VALUES (:id, :p, 'PULSE', 0, 'test', now(), 'test', now())
                    """)
                    .param("id", UUID.randomUUID())
                    .param("p", patientId)
                    .update())
            .hasMessageContaining("vital_sign_value_chk");
}
```

Kit: `kit/servlet/src/integrationTest/java/{{rootPath}}/integration/` (its cleanup is the
reactive one, line for line). Templates: `templates/servlet/test/…`, including
`test/adapter/out/api/{{Remote}}ClientAdapterTest.java`, and `templates/servlet/integrationTest/…`.

### Rules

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
