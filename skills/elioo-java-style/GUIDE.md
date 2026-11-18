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

_Written in a later task._

## 5. Naming and dependency direction

_Written in a later task._

## 6. Inbound: controllers and functional repos

_Written in a later task._

## 7. Logging

_Written in a later task._

## 8. Errors and responses

_Written in a later task._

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
