# The elioo Java style guide

How Tanvir writes Java and Spring Boot services: the module setup, the hexagonal layout down
to which file holds which code, logging, errors, persistence, tests, build and ship.

Every section is complete on its own and ends with `### Rules`. A section points to another
only as `§<n>`. The section headings are fixed so a section can be found by number:
`grep -n '^## ' GUIDE.md`.

## 0. How to use this guide

### What counts as the style

When the sources this guide was written from disagree, the higher row wins. Anything that is
in none of them is not a rule yet: ask, or propose it (§14), never invent it.

| Rank | Source | What it decides |
|---|---|---|
| 1 | user-management (its architecture rulebook, `.claude/rules`, ArchitectureTest, Checkstyle) | Slice layout, naming, the one contract (`ApiResponse`, `ErrorCode`, `AppException`), persistence, Liquibase, `PiiMasker`, log levels, test style, build gates |
| 2 | pin-service, program-management | Only what rank 1 does not cover: the request/response web filter, MDC propagation, WireMock for outbound HTTP, the logback appenders |
| 3 | elioo-health library modules | How a shared library module is built: real auto-configuration, properties, `java-library` + `maven-publish` |
| 4 | sms-alert-v2 | Only the layout idea: `shared/` split by concern, `services/` for deployables |

Retired from older code, never written again: a base router and base handler, an
exception-handler utility taking `(HttpStatus, message)`, a Gson `toString` with a masking
annotation, logging whole objects at INFO, and `onErrorResume` for compensation. Their
replacements are `@RestController` (§6), `AppException(ErrorCode)` (§8), `PiiMasker` and the
levels table (§7), and `Mono.usingWhen` (§8).

### Naming for new code

New code is elioo code: packages `com.elioo.<service>` (shared modules
`com.elioo.shared.<module>`), Gradle group `com.elioo`, properties `elioo.*`, domain
`eliooo.org`, CI on GitHub Actions, images on GHCR, libraries on GitHub Packages. Platform
specifics are written generically: "the identity the edge injects", "wherever the system
guards routes".

### The repo you are in comes first

- The repo's **written** rules win: its `CLAUDE.md`, `.claude/rules`, and build
  configuration. The guide fills everything they do not cover.
- Whatever the repo already does structurally also wins: its package root (an existing
  `com.acme.x` stays `com.acme.x`), single or multi-module shape, `@RestController` or router
  + handler, Liquibase or Flyway. A Flyway repo gets Flyway migrations, never Liquibase files.
- Unwritten habits in surrounding code are not rules. Where the repo is silent and the code
  around you disagrees with the guide, follow the guide in the code you write and report the
  difference.

### Badges

Every rule in a `### Rules` list carries one badge:

- **Enforced**: a build check fails when the rule is broken (Checkstyle, ArchUnit, Spotless,
  JaCoCo, a test) in the source repos today.
- **Enforced (kit)**: enforced by a file in this skill's `kit/`. The kit is **unverified
  until `elioo-java-template` exists**: it has not been compiled or run, so treat these as
  Convention in any project that has not applied the kit and seen the check fail on a
  deliberate violation.
- **Convention**: checked in review, not by the build.

A rule that came from an accepted proposal ends with `(accepted: P<n>)`; `decisions.md`
has the evidence and the date.

### Where the examples live

The samples use one service, `health-record` (package `com.elioo.healthrecord`), and one
slice, `vitalsign` (a patient records a blood pressure or a pulse). `templates/` holds the
same files with placeholders (`{{root}}`, `{{Feature}}`, `{{feature}}`, …; see
`templates/README.md`). `kit/` holds the files a new project copies on day one.

## 1. Repository shape

A repository holds either one service or a platform of shared modules plus services.

**Single module until two services share code.** A repo with one service and nothing to
share stays a single Gradle module, with its infrastructure in a `core/` package inside the
service (§4). This is the shape of user-management today.

**Multi-module once two services need the same code.** Then the repo becomes:

```
health-platform/
├── settings.gradle               includes every module below
├── build.gradle                  allprojects{} + subprojects{}: toolchain, BOM, Lombok, gates (§2)
├── gradle/libs.versions.toml     one version per library (§2)
├── config/checkstyle/checkstyle.xml
├── shared/                       infrastructure only, never business logic (§3)
│   ├── core-commons/             ApiResponse, ErrorCode, AppException, PiiMasker
│   ├── web-starter/              IWebFilter, HooksConfig (MDC), GlobalExceptionHandler
│   ├── observability-starter/    logback-spring.xml, tracing
│   ├── db-starter/               R2DBC config, BaseRepositoryCustomImpl, criteria
│   └── llm-client/               a vendor wrapper: thin SDK adapter + properties
└── services/
    └── health-record/            one deployable: features only, no core/ copy
        ├── build.gradle
        ├── Dockerfile
        └── src/…
```

```groovy
// settings.gradle
rootProject.name = 'health-platform'

// shared: real Spring Boot starters, published to the package registry
include 'shared:core-commons'
include 'shared:web-starter'
include 'shared:observability-starter'
include 'shared:db-starter'

// services: deployables
include 'services:health-record'
```

- `shared/` is split by concern, one module per concern. A shared module never depends on a
  service; Gradle refuses the cycle.
- `services/` holds deployables only. A service in a multi-module repo has no `core/` copy:
  its infrastructure comes from `shared/`.
- Moving from single to multi-module: the service's `core/` package moves into `shared/`
  as it is (§3), and the service keeps its slices.
- Each service has its own `Dockerfile` next to its `build.gradle` (§12).

Kit: `kit/gradle/settings.gradle`.

### Rules

- **Convention** A repo with one service and nothing to share is a single module with a `core/` package; it becomes multi-module only when a second service needs the same code.
- **Convention** Multi-module layout is `shared/<module>/` for infrastructure and `services/<service>/` for deployables, with one root `settings.gradle`, `build.gradle`, `gradle/libs.versions.toml` and `config/checkstyle/`.
- **Enforced** `shared/` never depends on `services/` (Gradle refuses the project cycle).
- **Convention** Nothing in `shared/` holds business logic; a retry policy for one partner's API is service code.
- **Convention** A service in a multi-module repo has no copy of `core/`.

## 2. Gradle

### Root build file

The root `build.gradle` configures every module once. Modules add only what is theirs.

```groovy
plugins {
    id 'org.springframework.boot' version '3.4.2' apply false
    id 'io.spring.dependency-management' version '1.1.7' apply false
    id 'com.diffplug.spotless' version '6.25.0' apply false
    id 'org.sonarqube' version '5.1.0.4882'
}

allprojects {
    group = 'com.elioo'
    version = '0.0.1-SNAPSHOT'
    repositories { mavenCentral() }
}

subprojects {
    apply plugin: 'java'
    apply plugin: 'io.spring.dependency-management'
    apply plugin: 'checkstyle'
    apply plugin: 'jacoco'
    apply plugin: 'com.diffplug.spotless'

    java {
        toolchain { languageVersion = JavaLanguageVersion.of(21) }
    }

    configurations {
        compileOnly { extendsFrom annotationProcessor }
    }

    dependencyManagement {
        imports { mavenBom 'org.springframework.boot:spring-boot-dependencies:3.4.2' }
    }

    dependencies {
        compileOnly 'org.projectlombok:lombok'
        annotationProcessor 'org.projectlombok:lombok'
        testCompileOnly 'org.projectlombok:lombok'
        testAnnotationProcessor 'org.projectlombok:lombok'

        testImplementation 'org.springframework.boot:spring-boot-starter-test'
        testImplementation 'io.projectreactor:reactor-test'
        testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
    }

    tasks.withType(JavaCompile).configureEach {
        options.compilerArgs.add('-parameters')
    }

    checkstyle {
        configFile = rootProject.file('config/checkstyle/checkstyle.xml')
    }

    tasks.named('test') {
        useJUnitPlatform()
        // logback-spring.xml writes to LOG_DIR; the production path is not writable in CI
        systemProperty 'LOG_DIR', "${layout.buildDirectory.get().asFile}/test-logs"
        finalizedBy jacocoTestReport
    }
}
```

What each block is for:

- **Toolchain** `JavaLanguageVersion.of(21)`: every module compiles with Java 21 whatever
  JDK runs Gradle.
- **Boot BOM** through `dependencyManagement`: library versions Spring Boot manages are never
  written by hand.
- **Lombok in all four scopes** (`compileOnly`, `annotationProcessor`, `testCompileOnly`,
  `testAnnotationProcessor`): tests use builders too.
- **`-parameters`**: Spring binds `@PathVariable`/`@RequestParam` and constructor names by
  reflection; without it, binding by name breaks.
- **Checkstyle, JaCoCo, Spotless** applied to every module (§12).
- **`LOG_DIR` system property in tests**: `logback-spring.xml` (§7) writes files under
  `LOG_DIR`; tests point it into `build/` so they never need the production path.

### Service build file

```groovy
// services/health-record/build.gradle
plugins {
    id 'org.springframework.boot'
}

bootJar { archiveFileName = 'health-record.jar' }

dependencies {
    implementation project(':shared:web-starter')
    implementation project(':shared:observability-starter')
    implementation project(':shared:db-starter')

    implementation 'org.springframework.boot:spring-boot-starter-webflux'
    implementation 'org.springframework.boot:spring-boot-starter-validation'
    implementation 'org.springframework.boot:spring-boot-starter-actuator'
    implementation 'org.springframework.boot:spring-boot-starter-data-r2dbc'
    implementation 'org.liquibase:liquibase-core'
    implementation libs.modelmapper
    implementation libs.springdoc.webflux
    runtimeOnly 'org.postgresql:r2dbc-postgresql'
    runtimeOnly 'org.postgresql:postgresql'          // Liquibase runs over JDBC

    testImplementation 'org.mockito:mockito-junit-jupiter'
    testImplementation 'org.assertj:assertj-core'
    testImplementation libs.archunit
}

jacocoTestCoverageVerification {
    violationRules {
        rule { limit { counter = 'LINE';   minimum = 0.70 } }
        rule { limit { counter = 'BRANCH'; minimum = 0.50 } }
    }
}

tasks.named('check') { dependsOn jacocoTestCoverageVerification }
```

In a single-module repo the root `build.gradle` holds both halves: the `subprojects {}`
content at top level plus the service's dependencies.

### Version catalog

Every version that the Boot BOM does not manage lives in `gradle/libs.versions.toml`. Build
files never type a version; they say `libs.testcontainers.postgres`.

```toml
[versions]
spring-boot     = "3.4.2"
testcontainers  = "2.0.3"
modelmapper     = "3.2.2"
springdoc       = "2.8.4"
archunit        = "1.3.0"
wiremock        = "3.3.1"
logstash        = "7.4"
resilience4j    = "2.2.0"

[libraries]
modelmapper              = { module = "org.modelmapper:modelmapper",                    version.ref = "modelmapper" }
springdoc-webflux        = { module = "org.springdoc:springdoc-openapi-starter-webflux-ui", version.ref = "springdoc" }
testcontainers-postgres  = { module = "org.testcontainers:testcontainers-postgresql",    version.ref = "testcontainers" }
testcontainers-junit     = { module = "org.testcontainers:testcontainers-junit-jupiter", version.ref = "testcontainers" }
testcontainers-r2dbc     = { module = "org.testcontainers:testcontainers-r2dbc",         version.ref = "testcontainers" }
archunit                 = { module = "com.tngtech.archunit:archunit-junit5",            version.ref = "archunit" }
wiremock                 = { module = "org.wiremock:wiremock-standalone",                version.ref = "wiremock" }
logstash-encoder         = { module = "net.logstash.logback:logstash-logback-encoder",  version.ref = "logstash" }
resilience4j-reactor     = { module = "io.github.resilience4j:resilience4j-reactor",     version.ref = "resilience4j" }

[plugins]
spring-boot = { id = "org.springframework.boot", version.ref = "spring-boot" }
```

An old repo with typed versions migrates to the catalog when its build is next touched.

### The integrationTest suite

Unit tests and integration tests are separate suites. `./gradlew test` is fast and needs no
Docker; `./gradlew check` (and so `./gradlew build`) runs both.

```groovy
testing {
    suites {
        test { useJUnitJupiter() }
        integrationTest(JvmTestSuite) {
            dependencies {
                implementation project()
                implementation libs.testcontainers.postgres
                implementation libs.testcontainers.junit
                implementation libs.testcontainers.r2dbc
                implementation libs.wiremock
            }
            targets {
                all {
                    testTask.configure {
                        shouldRunAfter(test)
                        systemProperty 'LOG_DIR', "${layout.buildDirectory.get().asFile}/test-logs"
                    }
                }
            }
        }
    }
}

tasks.named('check') { dependsOn testing.suites.integrationTest }
```

Sources live in `src/integrationTest/java` and `src/integrationTest/resources` (§4, §11).
The suite is never removed from `check`.

Kit: `kit/gradle/build.gradle`, `kit/gradle/service.build.gradle`,
`kit/gradle/libs.versions.toml`, `kit/gradle/integration-test-suite.gradle`,
`kit/gradle/spotless.gradle`.

### Rules

- **Convention** The root build applies `java`, dependency management, Checkstyle, JaCoCo and Spotless to every module and sets toolchain `JavaLanguageVersion.of(21)`.
- **Convention** Spring Boot's BOM manages library versions; Lombok is declared in `compileOnly`, `annotationProcessor`, `testCompileOnly` and `testAnnotationProcessor`.
- **Convention** Every `JavaCompile` task passes `-parameters`.
- **Convention** Test tasks set the `LOG_DIR` system property to a directory under `build/`.
- **Convention** Every version the BOM does not manage is in `gradle/libs.versions.toml`; build files reference `libs.*`, never a typed version. (accepted: P4)
- **Convention** Integration tests are a `jvm-test-suite` named `integrationTest` under `src/integrationTest/java`, and `check` depends on it. (accepted: P3)
- **Enforced** JaCoCo verification (line 70%, branch 50%) is part of `check` (§12).

## 3. Shared modules

A shared module is a real Spring Boot starter, not a folder of classes a service scans.

### Rules for building one

- It has `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
  listing its auto-configuration class. It loads because it is on the classpath, never
  because a service scans its package.
- Every bean is `@ConditionalOnMissingBean`, so a service replaces one by declaring its own;
  the whole module switches off with `elioo.<module>.enabled=false`.
- Settings come from one `@ConfigurationProperties` class with the prefix `elioo.<module>`.
- Package root is `com.elioo.shared.<module>`, separate from every service root.
- Gradle plugins `java-library` and `maven-publish`. `api` only for types other modules
  compile against (the module's own types, and the starter it wraps); everything else,
  vendor SDKs above all, is `implementation`.
- Internals live in a `…internal` package, package-private where possible; an ArchUnit rule
  in each service can forbid importing `..internal..` (not yet in the source repos).
- No business logic and no secrets. Settings come from the service's environment; a shared
  module in a public repo is public source.

```groovy
// shared/web-starter/build.gradle
plugins {
    id 'java-library'
    id 'maven-publish'
}

description = 'Request/response logging, MDC propagation, one exception handler'

dependencies {
    api project(':shared:core-commons')
    api 'org.springframework.boot:spring-boot-starter-webflux'
    api 'io.micrometer:micrometer-tracing-bridge-brave'

    implementation 'org.springframework.boot:spring-boot-autoconfigure'
    annotationProcessor 'org.springframework.boot:spring-boot-configuration-processor'
}

publishing {
    publications {
        maven(MavenPublication) { from components.java }
    }
}
```

```
# shared/web-starter/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
com.elioo.shared.web.WebStarterAutoConfiguration
```

```java
package com.elioo.shared.web;

/**
 * Loaded because it is on the classpath, never by a component scan.
 * Every bean can be replaced by a service ({@code @ConditionalOnMissingBean})
 * and the whole starter switched off with {@code elioo.web.enabled=false}.
 */
@AutoConfiguration
@EnableConfigurationProperties(WebStarterProperties.class)
@ConditionalOnProperty(prefix = "elioo.web", name = "enabled", havingValue = "true", matchIfMissing = true)
public class WebStarterAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public IWebFilter iWebFilter(Tracer tracer, WebStarterProperties properties) {
        return new IWebFilter(tracer, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public HooksConfig hooksConfig() {
        return new HooksConfig();
    }

    @Bean
    @ConditionalOnMissingBean
    public GlobalExceptionHandler globalExceptionHandler(WebStarterProperties properties) {
        return new GlobalExceptionHandler(properties);
    }
}
```

### How a service uses one

1. **Automatic.** Add the dependency and write nothing. Spring Boot reads
   `AutoConfiguration.imports` and registers the filter, the MDC hook and the exception
   handler. To replace one, declare your own bean of that type; to drop the starter, set
   `elioo.web.enabled=false`.
2. **Direct calls.** Plain imports from `core-commons`: `throw new AppException(…)`,
   `PiiMasker.username(…)`, `ApiResponse.created(…)`. Ordinary Java classes, no Spring.
3. **Injected beans behind the service's own port.** A vendor wrapper (for example
   `llm-client`) exposes an interface bean. Only the service's `adapter/out` injects it,
   behind a port the service owns. The domain and the service layer never see a shared
   vendor type.

### How the jar arrives

- **Same repo:** `implementation project(':shared:web-starter')`. `bootJar` copies it into
  `BOOT-INF/lib`; every service builds against the current code.
- **Another repo:** published to private GitHub Packages and pinned, for example
  `com.elioo.shared:web-starter:1.2.0`. Nothing changes in a service until it bumps the
  version.

### ErrorCode across modules

Shared code cannot extend a service's enum, so in `core-commons` `ErrorCode` is an
interface and every service keeps its own enum. What used to be hard-coded in the handler
becomes a property per service. (In a single-module repo `ErrorCode` stays the one enum in
`core/validation/`, §8.)

```java
// shared/core-commons
package com.elioo.shared.commons.error;

public interface ErrorCode {

    /** UPPER_SNAKE_CASE, domain-prefixed; enums supply it for free. */
    String name();

    int getHttpStatus();

    String getMessage();
}

// services/health-record: each service keeps its own enum
package com.elioo.healthrecord.core.validation;

@Getter
public enum HealthRecordErrorCode implements ErrorCode {

    PATIENT_NOT_FOUND(404, "Patient not found"),
    VITAL_VALUE_SHAPE_INVALID(400, "Blood pressure needs two values; other readings need one"),
    DATABASE_ERROR(500, "Database operation failed");

    private final int httpStatus;
    private final String message;

    HealthRecordErrorCode(int httpStatus, String message) {
        this.httpStatus = httpStatus;
        this.message = message;
    }
}
```

```properties
elioo.web.exception-handler.base-packages=com.elioo.healthrecord
elioo.web.problem-base-uri=https://api.eliooo.org/errors/
```

### Planned starters

| Module | Holds |
|---|---|
| `core-commons` | `ApiResponse`, `ProblemDetail`, `interface ErrorCode`, `AppException`, `ErrorCodes`, `PiiMasker` (plain Java, no auto-configuration) |
| `web-starter` | `IWebFilter`, `HooksConfig`, `GlobalExceptionHandler` |
| `observability-starter` | `logback-spring.xml`, tracing |
| `db-starter` | R2DBC configuration, `GenericRepository`, `BaseRepositoryCustomImpl`, `DynamicCriteriaBuilder` |

Start with `web-starter`. Until the starters exist, a new project gets the same code as a
`core/` package from `kit/` (§4); when a second service appears, that package moves into
`shared/`.

### Rules

- **Convention** A shared module registers through `META-INF/spring/…AutoConfiguration.imports`; services never component-scan a shared package.
- **Convention** Every bean in a shared module is `@ConditionalOnMissingBean`, and the module can be switched off with `elioo.<module>.enabled=false`.
- **Convention** A shared module has one `@ConfigurationProperties` class with prefix `elioo.<module>`.
- **Convention** Package root `com.elioo.shared.<module>`; plugins `java-library` and `maven-publish`.
- **Convention** Vendor SDKs are `implementation`, never `api`; `api` is for the module's own types and the starter it wraps.
- **Convention** Internals live in `..internal..`, package-private where possible; services never import them (an ArchUnit rule for this is not yet in any source repo).
- **Convention** No business logic and no secrets in a shared module.
- **Convention** A shared vendor bean is injected only in the service's `adapter/out`, behind the service's own port.
- **Convention** Same repo: `implementation project(':shared:<module>')`; another repo: a pinned version from GitHub Packages.
- **Convention** Shared `core-commons` declares `interface ErrorCode`; each service implements it with its own enum; the handler's base package and problem URL are properties. (accepted: P12)
- **Convention** Infrastructure is published as shared starters instead of copied between repos. (accepted: P5)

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
│   │   │                                DynamicCriteriaBuilder
│   │   ├── config/                      HooksConfig, WebClientConfig, ModelMapperConfig,
│   │   │                                R2dbcConfig, TransactionalConfig, JacksonConfig, OpenApiConfig
│   │   ├── filters/                     IWebFilter, MDCKeys, HeaderNames
│   │   ├── response/                    ApiResponse, ApiMeta, ProblemDetail, PaginationMeta
│   │   ├── validation/                  ErrorCode, constraint/, rules/, validator/
│   │   ├── util/                        PiiMasker
│   │   ├── util/exception/              AppException, ErrorCodes
│   │   ├── event/                       in-process ApplicationEvents
│   │   └── featureflag/                 a small slice of its own
│   ├── patient/                         another slice
│   ├── devicesync/adapter/out/api/      an outbound HTTP adapter
│   └── vitalsign/                       the example slice
│       ├── domain/
│       │   ├── VitalSign.java
│       │   └── VitalType.java
│       ├── application/
│       │   ├── port/in/VitalSignUseCase.java
│       │   ├── port/in/dto/request/RecordVitalSignRequestDto.java
│       │   ├── port/in/dto/response/VitalSignResponseDto.java
│       │   ├── port/out/VitalSignPersistencePort.java
│       │   └── service/VitalSignService.java
│       └── adapter/
│           ├── in/controller/VitalSignController.java
│           ├── out/persistence/VitalSignPersistenceAdapter.java
│           ├── out/persistence/entity/VitalSignEntity.java
│           ├── out/persistence/repository/VitalSignR2dbcRepository.java
│           └── out/persistence/repository/VitalSignR2dbcRepositoryImpl.java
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
`kit/src/main/java/{{rootPath}}/core/`.

| Folder / file | What goes there | Never there |
|---|---|---|
| `core/adapter/in/web/GlobalExceptionHandler.java` | The one `@RestControllerAdvice` for the root package: maps `AppException` and validation errors to `ProblemDetail` inside `ApiResponse` (§8) | A second advice class |
| `core/base/` | `BaseDomain`, `BaseEntity` markers; `GenericRepository`, `GenericRepositoryCustom`, `BaseRepositoryCustomImpl` (live-row reads, criteria, paging, update by id); `DynamicCriteriaBuilder` (§9) | `BaseService`, `BaseUseCase`, `BaseController`, a base adapter or port, `updateByFilter` |
| `core/config/` | Spring wiring: `HooksConfig` (MDC across threads, §7), `WebClientConfig`, `ModelMapperConfig`, `R2dbcConfig`, `TransactionalConfig`, `JacksonConfig`, `OpenApiConfig` | `@Transactional`; feature beans |
| `core/filters/` | `IWebFilter` (timing headers, MDC, one request line and one response line, §7), `MDCKeys`, `HeaderNames` (string constants, so annotations can use them) | Header values in logs |
| `core/response/` | `ApiResponse` (the one envelope), `ApiMeta`, `ProblemDetail` (RFC 7807), `PaginationMeta` (§8) | A second envelope |
| `core/validation/` | `ErrorCode` (the one catalogue), `constraint/` (custom Bean Validation annotations such as a mobile-number or national-ID check), `rules/`, `validator/` | Re-implemented constraints in a slice |
| `core/util/PiiMasker.java` | The single place personal data is masked for logs (§7) | Local mask helpers |
| `core/util/exception/AppException.java` | The one exception type the code throws (§8) | Other exception types for business errors |
| `core/util/exception/ErrorCodes.java` | `ErrorCodes.of(e)`: what a pass-through log line may say about a failure (§7) | |
| `core/event/` | In-process Spring `ApplicationEvent`s consumed inside this service | Contracts with other services; outbound events go through a messaging slice |
| `core/featureflag/` | A small hexagonal slice: `port/in` strategy, `port/out` client port, `adapter/out/api` to the flag service | A slice reading the flag service directly |

### A slice

One package per feature, hexagonal inside. Each file's template is under
`templates/main/` with the same relative path.

| Path in the slice | Holds | Rules |
|---|---|---|
| `domain/{{Feature}}.java` | The framework-free model and its rules as methods (`hasValidValueShape()`). No suffix. | Lombok allowed; no Spring, Jakarta, R2DBC, ModelMapper or adapter type |
| `domain/{{Feature}}Type.java` | Enums that carry their data (a unit per type) | No switch statements spread around the slice |
| `application/port/in/{{Feature}}UseCase.java` | The slice's public surface; Javadoc on every method says who calls it and what it guarantees | The only type another slice may call |
| `application/port/in/dto/request/*RequestDto.java` | Request bodies with Bean Validation and `@Schema` on every field | Rules needing two fields together go in the domain |
| `application/port/in/dto/response/*ResponseDto.java` | What the API returns, built with `static from(domain)`; leaves out audit actors and `deleted_at` | |
| `application/port/out/{{Feature}}PersistencePort.java` | Only the operations this slice needs, in domain types | Never an entity in a signature |
| `application/port/out/*ClientPort.java` | What the slice needs from another service, in domain types | |
| `application/service/{{Feature}}Service.java` | Implements the use case: resolves identity, applies the rules, calls the ports, logs every stage (§7) | Throws `AppException(ErrorCode)` only; never imports an adapter |
| `adapter/in/controller/{{Feature}}Controller.java` | HTTP binding (§6) | No business rule |
| `adapter/out/persistence/{{Feature}}PersistenceAdapter.java` | Implements the port; maps entity ↔ domain by hand or with ModelMapper for flat shapes; wraps database errors (§9) | No `*Mapper` class |
| `adapter/out/persistence/entity/{{Feature}}Entity.java` | `@Table(schema, name)`, `Persistable<String>`, audit columns, `deleted_at` (§9) | |
| `adapter/out/persistence/repository/{{Feature}}R2dbcRepository.java` | `GenericRepository` plus queries the criteria cannot express | No logging; every hand-written query filters `deleted_at IS NULL` |
| `adapter/out/persistence/repository/{{Feature}}R2dbcRepositoryImpl.java` | The custom fragment, `extends BaseRepositoryCustomImpl`; the exact `{Name}Impl` name is required or the context does not start | |
| `adapter/out/api/{{Remote}}ClientAdapter.java` | Outbound HTTP: implements a `*ClientPort`; `adapter/out/api/client/` holds the `WebClient` calls, `adapter/out/api/dto/` the wire shapes with `toDomain()` (§9) | |
| `adapter/in/router/`, `adapter/in/handler/` | Only in a functional repo (§6) | Both styles in one service |

A sub-slice nests the same layout under its parent: `persona/doctor/discovery/domain/…`.

### src/main/resources

| File | Holds |
|---|---|
| `application.properties` | Shared defaults; every secret and URL comes from an environment variable (§12) |
| `application-{local,dev,staging,prod}.properties` | Profile overrides |
| `logback-spring.xml` | Console, JSON file and error file appenders (§7) |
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

## 5. Naming and dependency direction

The suffix of a class decides its package; the package says what it is.

| Suffix | Lives only in | Is |
|---|---|---|
| `*Controller` | `adapter/in/controller` | `@RestController`: HTTP binding, `@Valid`, the identity header, wraps in `ApiResponse` |
| `*UseCase` | `application/port/in` | The slice's public surface: the only thing another slice may call |
| `*RequestDto` / `*ResponseDto` | `application/port/in/dto/{request,response}` | Wire shapes; Bean Validation on requests, `static from(domain)` on responses |
| `*Service` | `application/service` | Implements the use case; business rules live here and in the domain |
| `*PersistencePort` / `*ClientPort` | `application/port/out` | What the service needs from outside, in domain types only |
| `*PersistenceAdapter` | `adapter/out/persistence` | Implements the port; maps entity ↔ domain; wraps database errors in `AppException(DATABASE_ERROR)` |
| `*ClientAdapter` | `adapter/out/api` | Outbound HTTP; `WebClient` in `client/`, wire DTOs in `dto/` |
| `*Entity` | `adapter/out/persistence/entity` | `@Table`, `Persistable<String>`, UUID minted in `isNew()` |
| `*R2dbcRepository` + `*R2dbcRepositoryImpl` | `adapter/out/persistence/repository` | `GenericRepository` plus a fragment named exactly `{Name}Impl` |
| `*Router` / `*Handler` | `adapter/in/router` / `adapter/in/handler` | Functional repos only (§6) |
| no suffix | `domain` | The framework-free model: `VitalSign`, not `VitalSignDomain` |
| `*Config` / `*Util` | `core/config` / `core/util` | Spring configuration / static helpers |

Method names on a use case say who acts on what: `recordOwn`, `listOwn`, `findForDoctor`.
Constants are `UPPER_SNAKE_CASE`; error codes are domain-prefixed (`VITAL_VALUE_SHAPE_INVALID`).

### Never

- A version suffix on a class (`…V2`). The package or the path says the version.
- A `*Mapper` class. Mapping happens in the persistence adapter: ModelMapper for flat
  objects, a private method when nesting is involved.
- `.block()` (or `.blockFirst()`, `.blockLast()`) outside tests.
- Package names with `_` or capitals.

### Dependency direction

```
adapter/in ──▶ application/port/in ◀── application/service ──▶ application/port/out ◀── adapter/out
                                              │
                                              ▼
                                           domain
```

- `domain` imports no Spring, Jakarta, R2DBC, ModelMapper or adapter type.
- `application` imports no `adapter`.
- Another slice is reached through its `*UseCase` only, never its service, adapter, entity
  or repository.
- Controllers return DTOs, never domain objects.
- Shared vendor types stay in `adapter/out` (§3).

### Lombok and types

- Domain, DTO, entity: `@Data @Builder @NoArgsConstructor @AllArgsConstructor`.
- Beans: `@RequiredArgsConstructor` with `private final` fields; never field injection.
- Every class with logic: `@Slf4j`.
- `Instant` for time; a local zone (for example `Asia/Dhaka`) only when formatting for
  people.
- Ids are `String` UUIDs.
- Reactive end to end: `Mono`/`Flux` from controller to repository.

`ArchitectureTest` (kit: `kit/src/test/java/{{rootPath}}/ArchitectureTest.java`) checks the
layer and suffix rules on every build.

### Rules

- **Enforced** Each suffix lives only in its package (table above) (ArchitectureTest).
- **Enforced** `domain` depends on no Spring, Jakarta, R2DBC, ModelMapper or `adapter` type (ArchitectureTest).
- **Enforced** `application` depends on no `adapter` (ArchitectureTest).
- **Enforced** No `.block()` outside tests (Checkstyle).
- **Convention** Domain classes carry no suffix; no class carries a version suffix.
- **Convention** No `*Mapper` classes; mapping lives in the persistence adapter.
- **Convention** Another slice is called only through its `*UseCase`.
- **Convention** Controllers return DTOs, never domain objects.
- **Convention** Lombok: `@Data @Builder @NoArgsConstructor @AllArgsConstructor` on data classes, `@RequiredArgsConstructor` + `private final` on beans, `@Slf4j` on classes with logic; never field injection.
- **Convention** `Instant` for time; String UUID ids.

## 6. Inbound: controllers and functional repos

### Which style

- **New service or new slice: `@RestController`** in `adapter/in/controller`. `@Valid` runs
  the custom constraints, one `GlobalExceptionHandler` covers every controller, and
  springdoc reads `@Operation`.
- **One style per service.** A repo that is already functional (router + handler) stays
  functional, and new endpoints there follow it. Never convert a repo just for style.
- Functional fits a route table that is the product itself: a gateway, a proxy, routes built
  at runtime, per-group filter chains.

### A controller

- Path: `/api/v<n>/<service>/<role>/<resource>`, for example
  `/api/v2/health-record/patient/vitals`. `<role>` is who calls it (`patient`, `doctor`,
  `admin`), so access can be guarded by path wherever the system guards routes.
- Identity comes from the header the edge injects after verifying the token
  (`HeaderNames.IDENTITY`). It is resolved here and passed to the use case; the token is
  never re-validated in the service.
- `@Valid @RequestBody` on every body; `@RequestParam`/`@PathVariable` typed (enums, not
  strings).
- The result is wrapped in `ApiResponse` (`created`, `ok`, with `PaginationMeta` for
  lists) and returned as `Mono<ResponseEntity<ApiResponse<T>>>` (§8).
- `@Tag` on the class, `@Operation` on every method, `@Parameter` on headers, `@Schema` on
  DTO fields.
- Class Javadoc lists the endpoints and says where identity comes from.
- Log: entry at DEBUG, outcome at DEBUG, failure at DEBUG with `ErrorCodes.of(e)`. The
  request filter already logs every request at INFO (§7).
- No business rule, no repository, no entity.

```java
@RestController
@RequestMapping("/api/v2/health-record/patient/vitals")
@Tag(name = "Patient Vitals", description = "Record and list a patient's own vital signs")
@RequiredArgsConstructor
@Slf4j
public class VitalSignController {

    private final VitalSignUseCase useCase;

    @Operation(
        summary = "Record a vital sign",
        description = "Records a reading for the authenticated patient. Blood pressure needs both values; "
            + "a wrong shape returns 400 with code VITAL_VALUE_SHAPE_INVALID."
    )
    @PostMapping
    public Mono<ResponseEntity<ApiResponse<VitalSignResponseDto>>> recordOwn(
            @Parameter(description = "Identity injected by the edge from the verified token", required = true)
            @RequestHeader(HeaderNames.IDENTITY) String identity,
            @Valid @RequestBody RecordVitalSignRequestDto request) {

        log.debug("POST /patient/vitals type={}", request.getType());

        return useCase.recordOwn(identity, request)
            .map(created -> ResponseEntity
                .status(HttpStatus.CREATED)
                .body(ApiResponse.created(created, "Vital sign recorded successfully")))
            .doOnSuccess(response -> log.debug("POST /patient/vitals done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("POST /patient/vitals failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "List the caller's vital signs",
        description = "Live readings of one type, newest first. Always enveloped with meta.pagination.")
    @GetMapping
    public Mono<ResponseEntity<ApiResponse<List<VitalSignResponseDto>>>> listOwn(
            @Parameter(description = "Identity injected by the edge from the verified token", required = true)
            @RequestHeader(HeaderNames.IDENTITY) String identity,
            @RequestParam("type") VitalType type) {

        log.debug("GET /patient/vitals type={}", type);

        return useCase.listOwn(identity, type)
            .collectList()
            .map(readings -> ResponseEntity.ok(
                ApiResponse.ok(readings, "Vital signs retrieved successfully", PaginationMeta.single(readings.size()))));
    }
}
```

Template: `templates/main/adapter/in/controller/{{Feature}}Controller.java`.

### In a functional repo

When the repo already routes functionally, a slice gets a router and a handler instead of a
controller:

- `adapter/in/router/{{Feature}}Router.java`: a `@Configuration` with one
  `RouterFunction<ServerResponse>` bean. Paths come from `RouteNames` constants. Literal
  paths are registered before `{variable}` paths (`/vitals/latest` before `/vitals/{id}`),
  or the variable route captures them. Group checks go in `.before(…)`.
- `adapter/in/handler/{{Feature}}Handler.java`: binds the request, validates through an
  injected `jakarta.validation.Validator`, calls the use case, wraps the result in
  `ApiResponse`. No per-handler `onErrorResume`.
- Errors go through one `WebExceptionHandler` (`@RestControllerAdvice` does not apply to
  functional endpoints). It maps exactly as §8's handler does.
- API docs go in `@RouterOperations` on the router bean.
- Identity, logging and envelope rules are the same as for a controller.

Templates: `templates/functional/adapter/in/router/{{Feature}}Router.java`,
`templates/functional/adapter/in/handler/{{Feature}}Handler.java`.

### Rules

- **Enforced** `*Controller` classes live only in `adapter.in.controller` (ArchitectureTest).
- **Convention** New services and slices use `@RestController`; One style per service, and a functional repo stays functional.
- **Convention** Paths are `/api/v<n>/<service>/<role>/<resource>`.
- **Convention** Identity comes from the header the edge injects (`HeaderNames.IDENTITY`), resolved in the controller; the token is never re-validated in the service.
- **Convention** Every request body is `@Valid`; every response is an `ApiResponse` inside `ResponseEntity`.
- **Convention** `@Tag`, `@Operation`, `@Parameter` and `@Schema` document every endpoint.
- **Convention** Controllers log at DEBUG only (entry, outcome, `ErrorCodes.of(e)` on failure) and hold no business rule.
- **Convention** Functional repos: `adapter/in/router` + `adapter/in/handler`, `RouteNames` constants, literal paths before `{variable}` paths, group checks in `.before(…)`, an injected `Validator`, one `WebExceptionHandler`, docs in `@RouterOperations`.

## 7. Logging

Log a lot, at the right level. Every layer logs every outcome; only the place where a thing
is decided or fails logs above DEBUG. Production at INFO shows one line per event; DEBUG
shows its whole path.

### Levels

| Level | Use for | Example |
|---|---|---|
| INFO | State changes and outcomes an operator would ask about | `Vital sign recorded: id={}, patientId={}, type={}` |
| WARN | A rejected or unresolvable request that is not a system fault, logged where the rejection is decided | `Patient not found: identity={}` with `PiiMasker.username(…)` |
| ERROR | An unexpected failure, logged where the cause is caught, the exception passed last so the stack trace is kept | `log.error("Vital sign insert failed: patientId={}", id, e)` |
| DEBUG | Anything per request or per row: entries, reads, cache hits, lines that pass an outcome along | `Recording vital sign: type={}` |

### Layer × outcome

| Layer | Entry | Success | Rejection | Failure |
|---|---|---|---|---|
| Controller / handler | DEBUG | DEBUG | DEBUG, passing | DEBUG, passing |
| Service | DEBUG | INFO, the outcome | WARN, where it decides | DEBUG, passing |
| Persistence / client adapter | DEBUG | DEBUG | — | ERROR + exception, where it is caught |
| `GlobalExceptionHandler` | — | — | WARN: status, code, path | ERROR: status, code, path, no stack trace |
| `IWebFilter` | INFO: one request line | INFO: one response line | INFO: response line | INFO: response line |

- Every reactive chain keeps `doOnSuccess`/`doOnComplete` and `doOnError`.
- **A passing line logs `ErrorCodes.of(e)`**: the `ErrorCode` name for an `AppException`,
  the exception's class name otherwise. It never logs `e.getMessage()`: a message can carry
  personal data.
- **An error is logged once**, with its exception, where the cause was caught. Every other
  layer passes it along at DEBUG. The handler logs status, code and path only. An error
  thrown outside any adapter gets its own ERROR line at the throw site.
- No logging inside validators or repository interfaces.

```java
public Mono<VitalSignResponseDto> recordOwn(String identity, RecordVitalSignRequestDto request) {
    log.debug("Recording vital sign: type={}", request.getType());

    return resolvePatient(identity)
            .flatMap(patient -> {
                VitalSign reading = /* built from the request, see the template */;
                if (!reading.hasValidValueShape()) {
                    log.warn("Vital sign rejected: patientId={}, type={}, code={}",
                            patient.getId(), reading.getType(), ErrorCode.VITAL_VALUE_SHAPE_INVALID);
                    return Mono.<VitalSign>error(new AppException(ErrorCode.VITAL_VALUE_SHAPE_INVALID));
                }
                return vitalSignPersistencePort.create(reading);
            })
            .map(VitalSignResponseDto::from)
            .doOnSuccess(saved -> log.info("Vital sign recorded: id={}, patientId={}, type={}",
                    saved.getId(), saved.getPatientId(), saved.getType()))
            .doOnError(e -> log.debug("Recording vital sign failed: type={}, error={}",
                    request.getType(), ErrorCodes.of(e)));
}

/** identity -> patient. A miss is a rejected request (WARN), not a system fault. */
private Mono<Patient> resolvePatient(String identity) {
    return patientUseCase.findByIdentity(identity)
            .switchIfEmpty(Mono.defer(() -> {
                log.warn("Patient not found: identity={}", PiiMasker.username(identity));
                return Mono.error(new AppException(ErrorCode.PATIENT_NOT_FOUND));
            }));
}
```

```java
// core/util/exception/ErrorCodes.java
public final class ErrorCodes {

    private ErrorCodes() {
    }

    public static String of(Throwable e) {
        if (e instanceof AppException appException) {
            return appException.getErrorCode().name();
        }
        return e == null ? "null" : e.getClass().getSimpleName();
    }
}
```

### What one request prints

`POST /api/v2/health-record/patient/vitals`, four outcomes. Lines marked `·` appear only at
DEBUG; at INFO each request is two to four lines.

```
201 recorded
  INFO  IWebFilter                   Request received: POST /api/v2/health-record/patient/vitals headers=[x-identity, content-type, trace-id] contentType=application/json
· DEBUG VitalSignController          POST /patient/vitals type=BLOOD_PRESSURE
· DEBUG VitalSignService             Recording vital sign: type=BLOOD_PRESSURE
· DEBUG VitalSignPersistenceAdapter  Vital sign persisted: id=3f9c…
  INFO  VitalSignService             Vital sign recorded: id=3f9c…, patientId=PT123456789, type=BLOOD_PRESSURE
· DEBUG VitalSignController          POST /patient/vitals done: status=201 CREATED
  INFO  IWebFilter                   Response sent: 201 CREATED in 44 ms

404 unknown patient
  WARN  VitalSignService             Patient not found: identity=PT1****789          (decided here)
· DEBUG VitalSignService             Recording vital sign failed: type=PULSE, error=PATIENT_NOT_FOUND
· DEBUG VitalSignController          POST /patient/vitals failed: error=PATIENT_NOT_FOUND
  WARN  GlobalExceptionHandler       Application error at /api/v2/health-record/patient/vitals: 404 PATIENT_NOT_FOUND

400 wrong shape
  WARN  VitalSignService             Vital sign rejected: patientId=PT123456789, type=BLOOD_PRESSURE, code=VITAL_VALUE_SHAPE_INVALID
· DEBUG …                            (passing lines, error=VITAL_VALUE_SHAPE_INVALID)
  WARN  GlobalExceptionHandler       Application error at …: 400 VITAL_VALUE_SHAPE_INVALID

500 database down
  ERROR VitalSignPersistenceAdapter  Vital sign insert failed: patientId=PT123456789
        io.r2dbc.postgresql…PostgresConnectionException: Cannot connect …   (the only stack trace)
· DEBUG …                            (passing lines, error=DATABASE_ERROR)
  ERROR GlobalExceptionHandler       Application error at …: 500 DATABASE_ERROR      (no stack trace)
```

### Never in a log line

- Clinical values and free text (PHI): `value=120 secondaryValue=80`, `note="chest pain"`.
- Personal data in clear: a username, mobile number, email or name. Mask it with
  `PiiMasker`, or better, log the id.
- Tokens and credentials: `Authorization: Bearer …`, passwords, codes sent to users.
- Identity-header values and header maps (`request.getHeaders()`).
- Cached values.
- Whole objects: a domain object, entity or DTO passed to `{}`. Log its id instead
  (`patientId={}`); the field name says which id you mean.
- `e.getMessage()`, anywhere.

Prompt and response bodies, OCR text and similar payloads are DEBUG at most, and only when
they hold no personal data.

### PiiMasker

`core/util/PiiMasker` is the one masker for logs. No local mask helpers: ten copies once
produced three different masks for the same number.

| Call | In | Out |
|---|---|---|
| `PiiMasker.mobile(v)` | `+8801711111111` | `****1111` (last 4) |
| `PiiMasker.username(v)` | `PT123456789` | `PT1****789` (first 3, last 3) |
| `PiiMasker.email(v)` | `rahim@example.com` | `r****@example.com` |
| `PiiMasker.name(v)` | `Rahim` | `R****` |

Null, blank or too-short input returns `****`. A partly shown value in an API response is a
wire contract, kept in its own method and never routed through `PiiMasker`.
Kit: `kit/src/main/java/{{rootPath}}/core/util/PiiMasker.java`.

### The request filter

`core/filters/IWebFilter` (a `WebFilter`) does four things per request:

1. Sets timing and trace headers (`HeaderNames.TRACE_ID`, the received time).
2. Puts `traceId`, `spanId`, `Method`, `Uri` and `Trace-Id` in the MDC.
3. Logs **one** request line at INFO with method, path, header names and content type, and
   **one** response line with status and duration. Header names only, never values; health
   and docs paths are skipped as noise.
4. Writes the MDC map into the Reactor context: `.contextWrite(ctx -> ctx.put("mdcContextMap", mdcContextMap))`.

```java
private void logRequest(ServerHttpRequest request) {
    if (isNoise(request.getURI().getPath())) {
        return;
    }
    log.info("Request received: {} {} headers={} contentType={}",
        request.getMethod(),
        request.getPath().value(),
        request.getHeaders().keySet(),
        request.getHeaders().getContentType());
}

private void logResponse(ServerWebExchange exchange, long startedAtMs) {
    exchange.getResponse().beforeCommit(() -> {
        log.info("Response sent: {} in {} ms",
            exchange.getResponse().getStatusCode(),
            System.currentTimeMillis() - startedAtMs);
        return Mono.empty();
    });
}
```

### MDC across threads

`core/config/HooksConfig` registers `Hooks.onEachOperator` so every Reactor operator copies
`mdcContextMap` from the subscriber context back into the MDC of whatever thread runs it.
Without it the trace id disappears after the first thread hop. The filter writes the map;
`HooksConfig` reads it. Kit: `kit/src/main/java/{{rootPath}}/core/config/HooksConfig.java`.

### logback-spring.xml

Three appenders, all on the root logger:

- `Console`: coloured pattern with app name, `spanId`, `traceId`, `Method`, `Uri` and
  `Trace-Id`. Keep this format; log collectors parse it.
- `JsonFile`: `LogstashEncoder` to `${LOG_DIR}/app-json.log` with the MDC keys, rolling by
  hour and size (10 MB, 30 days).
- `ErrorFile`: ERROR only, to `${LOG_DIR}/error.log`, rolling daily.

`LOG_DIR` defaults to `/var/log/elioo/<app>`; tests set it under `build/` (§2). Levels per
package switch by environment without a deploy:

```properties
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Kit: `kit/src/main/resources/logback-spring.xml`.

### Rules

- **Convention** Levels: INFO for outcomes, WARN where a request is rejected, ERROR where a failure is caught (exception last), DEBUG for everything else.
- **Convention** Every layer logs entry, success and failure as the layer × outcome table says; every reactive chain keeps `doOnSuccess`/`doOnError`.
- **Convention** A line that passes an error along is DEBUG and logs `ErrorCodes.of(e)`; no code logs `e.getMessage()`.
- **Convention** An error is logged once, with its exception, where the cause is caught; the handler logs status, code and path without a stack trace. (accepted: P9)
- **Convention** Never log PHI, personal data in clear, tokens, identity-header values, header maps, cached values or whole objects; log ids. (accepted: P11)
- **Convention** `PiiMasker` is the only masker for logs; response masking is separate.
- **Convention** The request filter logs one request line and one response line with header names only, never values. (accepted: P1)
- **Convention** The MDC travels through the filter's `contextWrite` and `HooksConfig`.
- **Convention** logback has the `Console`, `JsonFile` and `ErrorFile` appenders; package levels come from the environment.
- **Convention** No logging in validators or repository interfaces.
- **Convention** A masking annotation on fields (`@Sensitive`) is not used; whole objects are never logged instead. (rejected: P8)

## 8. Errors and responses

One exception type, one catalogue, one handler, one envelope.

### Throw

`new AppException(ErrorCode.X)`, `new AppException(ErrorCode.X, detail)` or
`new AppException(ErrorCode.X, detail, cause)`. The code carries its HTTP status. Business
errors are never another exception type, never `ResponseStatusException`, never a status set
by hand.

```java
@Getter
public class AppException extends RuntimeException {

    private final ErrorCode errorCode;
    private final String details;

    public AppException(ErrorCode errorCode) { … }
    public AppException(ErrorCode errorCode, String details) { … }
    public AppException(ErrorCode errorCode, String details, Throwable cause) { … }

    public int getHttpStatus() {
        return errorCode.getHttpStatus();
    }
}
```

**Details carry ids, never personal data.** `"Patient not found"` or
`"patientId=3f9c…"`; never `"User not found with username: " + username`. The detail can
reach the response. Log the masked value yourself at the throw site (§7). A unit test on the
handler asserts the detail never contains the input identity.

### Catalogue

One enum, `core/validation/ErrorCode`: UPPER_SNAKE_CASE, domain-prefixed, each constant
with its HTTP status and a default message free of personal data.

```java
@Getter
public enum ErrorCode {

    FIELD_REQUIRED(400, "Field is required"),
    FIELD_INVALID(400, "Field has invalid value"),
    PATIENT_NOT_FOUND(404, "Patient not found"),
    VITAL_VALUE_SHAPE_INVALID(400, "Blood pressure needs two values; other readings need one"),
    AUTH_FORBIDDEN(403, "Access denied"),
    DOWNSTREAM_UNAVAILABLE(503, "A dependent service is unavailable"),
    DATABASE_ERROR(500, "Database operation failed"),
    INTERNAL_ERROR(500, "Unexpected error");

    private final int httpStatus;
    private final String message;

    ErrorCode(int httpStatus, String message) { … }
}
```

In a multi-module repo `ErrorCode` is an interface in `core-commons` and each service has its
own enum (§3).

### Handle

One `GlobalExceptionHandler` (`@RestControllerAdvice` for the root package) in
`core/adapter/in/web/`. It maps `AppException`, `WebExchangeBindException` (Bean
Validation), `ConstraintViolationException`, `ServerWebInputException`, and a last-resort
`Exception` → `INTERNAL_ERROR`. It logs WARN for 4xx and ERROR for 5xx with status, code and
path, never the message and never the stack trace (the cause was logged where it was caught).

```java
@ExceptionHandler(AppException.class)
public Mono<ResponseEntity<ApiResponse<Void>>> handleAppException(AppException ex, ServerHttpRequest request) {
    ErrorCode errorCode = ex.getErrorCode();
    int httpStatus = errorCode.getHttpStatus();

    if (httpStatus >= 500) {
        log.error("Application error at {}: {} {}", request.getPath().value(), httpStatus, errorCode.name());
    } else {
        log.warn("Application error at {}: {} {}", request.getPath().value(), httpStatus, errorCode.name());
    }

    ProblemDetail problem = buildProblemDetail(errorCode, ex.getDetails(), request);
    return Mono.just(ResponseEntity.status(httpStatus).body(ApiResponse.error(problem)));
}
```

A functional repo has the same mapping in one `WebExceptionHandler` (§6).
Kit: `kit/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java`.

### The envelope

Every response body is an `ApiResponse` from `core/response/`:

```java
@Data @Builder @NoArgsConstructor @AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiResponse<T> {
    private boolean success;
    private int status;
    private String message;
    private T data;
    private ProblemDetail error;
    private ApiMeta meta;

    public static <T> ApiResponse<T> ok(T data, String message) { … }
    public static <T> ApiResponse<T> ok(T data, String message, PaginationMeta pagination) { … }
    public static <T> ApiResponse<T> created(T data, String message) { … }
    public static <T> ApiResponse<T> error(ProblemDetail problem) { … }
}
```

- `ApiMeta`: `timestamp`, `requestId` (the trace id), `version`, and `pagination` for lists.
- `PaginationMeta`: `offset`, `limit`, `totalElements`, `totalPages`; `PaginationMeta.single(n)`
  for an unpaged list.
- `ProblemDetail` (RFC 7807): `type` (problem base URI + slug), `title`, `status`, `detail`,
  `instance` (the path), `code` (the `ErrorCode` name), `timestamp`.

```json
{
  "success": true,
  "status": 201,
  "message": "Vital sign recorded successfully",
  "data": { "id": "3f9c1e0a-…", "patientId": "PT123456789", "type": "BLOOD_PRESSURE", "unit": "mmHg",
            "measuredAt": "2026-11-18T08:30:00Z", "createdAt": "2026-11-18T10:42:07.151Z" },
  "meta": { "timestamp": "2026-11-18T16:42:07.156+06:00", "requestId": "9b2e41c07d3a", "version": "v1" }
}
```

```json
{
  "success": false,
  "status": 404,
  "error": {
    "type": "https://api.eliooo.org/errors/not-found",
    "title": "Not Found",
    "status": 404,
    "detail": "Patient not found",
    "instance": "/api/v2/health-record/patient/vitals",
    "code": "PATIENT_NOT_FOUND",
    "timestamp": "2026-11-18T16:42:07.156+06:00"
  },
  "meta": { "timestamp": "2026-11-18T16:42:07.156+06:00", "requestId": "9b2e41c07d3a", "version": "v1" }
}
```

### Compensation: Mono.usingWhen, not onErrorResume

When a step has an outside side effect (an account created at the identity provider, an
uploaded file) and a later step fails, undo it with `Mono.usingWhen(resource, use,
onComplete, onError, onCancel)`. `onErrorResume` does not run on cancellation, so a client
that disconnects mid-request leaves an orphan.

```java
return Mono.usingWhen(
        identityPort.createAccount(request),                       // the side effect
        account -> persistencePort.create(toDomain(request, account)),
        account -> Mono.empty(),                                   // success: keep it
        (account, e) -> identityPort.deleteAccount(account.id()),  // failure: undo
        account -> identityPort.deleteAccount(account.id()));      // cancelled: undo
```

### Rules

- **Convention** Business errors are thrown as `AppException(ErrorCode[, detail[, cause]])` only.
- **Enforced** One `ErrorCode` catalogue in `core.validation`, each code with its HTTP status (ArchitectureTest).
- **Convention** Error codes are UPPER_SNAKE_CASE with a domain prefix; messages hold no personal data.
- **Convention** One `GlobalExceptionHandler` per root package; never a second `@RestControllerAdvice`.
- **Convention** The handler logs WARN (4xx) or ERROR (5xx) with status, code and path; no message, no stack trace. (accepted: P9)
- **Convention** Exception details carry ids, never personal data; a handler test asserts it. (accepted: P2)
- **Enforced** One `ApiResponse` envelope in `core.response` (ArchitectureTest); errors are RFC 7807 `ProblemDetail` inside it.
- **Convention** Compensation for outside side effects uses `Mono.usingWhen`, never `onErrorResume`.

## 9. Persistence

_Written in a later task._

## 10. Liquibase

_Written in a later task._

## 11. Tests

_Written in a later task._

## 12. Build and ship

_Written in a later task._

## 13. Adding a slice

_Written in a later task._

## 14. Decisions

_Written in a later task._
