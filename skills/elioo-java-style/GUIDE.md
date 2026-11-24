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
| 1 | the reference service (its architecture rulebook, `.claude/rules`, ArchitectureTest, Checkstyle) | Slice layout, naming, the one contract (`ApiResponse`, `ErrorCode`, `AppException`), persistence, Liquibase, `PiiMasker`, log levels, test style, build gates |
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
- **Enforced (kit)**: enforced by a check or test that ships in this skill's `kit/`, proven by
  `scripts/build-sample.sh` (and, for a rule, by a violation fixture that fails the build). In a
  project that has not copied that kit file it is a Convention.
- **Convention**: checked in review, not by the build. A rule whose only guard is a test the
  developer must remember to write is a Convention, however important it is.

A rule that came from an accepted proposal ends with `(accepted: P<n>)`; `decisions.md`
has the evidence and the date.

### Where the examples live

The samples use one service, `health-record` (package `com.elioo.healthrecord`), and one
slice, `vitalsign` (a patient records a blood pressure or a pulse). `templates/` holds the
same files with placeholders (`{{root}}`, `{{Feature}}`, `{{feature}}`, …; see
`templates/README.md`). `kit/` holds the files a new project copies on day one. Both are
proven: `scripts/build-sample.sh` in the skill's repo renders them into a sample service and
runs the full build, a compose smoke test, and one deliberate violation per Enforced rule.

Rules decided by the team on 2026-11-21 say `(decided: D<n>)`; see `decisions.md`, "Team
review 2026-11-21".

## 1. Repository shape

A repository holds either one service or a platform of shared modules plus services.

**Single module until two services share code.** A repo with one service and nothing to
share stays a single Gradle module, with its infrastructure in a `core/` package inside the
service (§4). This is the shape of the reference service today.

**Multi-module once two services need the same code.** Then the repo becomes:

```
health-platform/
├── settings.gradle               includes every module below
├── build.gradle                  allprojects{} + subprojects{}: toolchain, BOM, Lombok, gates (§2)
├── gradle/libs.versions.toml     one version per library (§2)
├── config/checkstyle/checkstyle.xml
├── shared/                       infrastructure only, never business logic (§3)
│   ├── core-commons/             ApiResponse, ErrorCode, AppException, PiiMasker
│   ├── web-starter/              IWebFilter, context propagation, GlobalExceptionHandler, security
│   ├── observability-starter/    logback-spring.xml, tracing
│   ├── db-starter/               R2DBC config, BaseRepositoryCustomImpl, criteria
│   └── llm-client/               a vendor wrapper: thin SDK adapter + properties
└── services/
    └── health-record/            one deployable: features only, no core/ copy
        ├── build.gradle
        └── src/…
```

```groovy
// settings.gradle
rootProject.name = 'health-platform'

// shared: real Spring Boot starters, published to the package registry.
// Include a module only once its directory exists: Gradle 9 refuses a missing project directory.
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
- Each service has its own `Dockerfile`, built with the repository root as context because it
  needs the root build files (§12); with several services, name them `Dockerfile.<service>`.

Kit: `kit/gradle/settings.gradle`. It ships with the `shared:` lines commented out: a new
project has no `shared/` modules yet, and Gradle 9 fails the build for an included project whose
directory does not exist. Uncomment a line when its module is created.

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
// Root build.gradle (multi-module). In a single-module repo, put the subprojects {} body at
// top level and add the service's dependencies from service.build.gradle. GUIDE §2.
plugins {
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.spring.dependency.management) apply false
    alias(libs.plugins.spotless) apply false
    alias(libs.plugins.sonarqube)
}

allprojects {
    group = 'com.elioo'
    version = '0.0.1-SNAPSHOT'
    repositories {
        mavenCentral()
    }
}

subprojects {
    apply plugin: 'java'
    apply plugin: 'io.spring.dependency-management'
    apply plugin: 'checkstyle'
    apply plugin: 'jacoco'
    apply plugin: 'com.diffplug.spotless'

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(21)
        }
    }

    configurations {
        compileOnly {
            extendsFrom annotationProcessor
        }
    }

    // The Boot BOM manages Testcontainers at 1.x; the catalog's version must win.
    ext['testcontainers.version'] = libs.versions.testcontainers.get()

    dependencyManagement {
        imports {
            mavenBom "org.springframework.boot:spring-boot-dependencies:${libs.versions.spring.boot.get()}"
        }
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

    // Spring binds parameter names by reflection.
    tasks.withType(JavaCompile).configureEach {
        options.compilerArgs.add('-parameters')
    }

    checkstyle {
        toolVersion = libs.versions.checkstyle.get()
        configFile = rootProject.file('config/checkstyle/checkstyle.xml')
        maxWarnings = 0
        ignoreFailures = false
    }
    // Checkstyle 10.x pulls in both guava and the legacy google-collections; prefer guava.
    configurations.checkstyle {
        resolutionStrategy.capabilitiesResolution.withCapability('com.google.collections:google-collections') {
            select('com.google.guava:guava:0')
        }
    }
    // The rules describe production code; tests legitimately block and have long fixtures.
    tasks.matching { it.name in ['checkstyleTest', 'checkstyleIntegrationTest'] }.configureEach {
        enabled = false
    }

    apply from: rootProject.file('gradle/spotless.gradle')

    tasks.named('test') {
        useJUnitPlatform()
        // logback-spring.xml writes to LOG_DIR; the production path is not writable in CI.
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
- **Checkstyle, JaCoCo, Spotless** applied to every module (§12). Checkstyle is off for
  `checkstyleTest` and `checkstyleIntegrationTest`: tests may `.block()` and have long fixtures.
- **`ext['testcontainers.version']`**: the Boot BOM pins Testcontainers at 1.x; this makes the
  catalog's version win.
- **`LOG_DIR` system property in tests**: `logback-spring.xml` (§7) writes files under
  `LOG_DIR`; tests point it into `build/` so they never need the production path.

### Service build file

```groovy
// services/{{service}}/build.gradle. GUIDE §2. Every non-BOM version comes from the catalog.
plugins {
    id 'org.springframework.boot'
}

bootJar {
    archiveFileName = '{{service}}.jar'
}

dependencies {
    // Shared starters, once they exist (GUIDE §3). Until then the service has core/ from the kit.
    // implementation project(':shared:web-starter')
    // implementation project(':shared:observability-starter')
    // implementation project(':shared:db-starter')

    implementation 'org.springframework.boot:spring-boot-starter-webflux'
    implementation 'org.springframework.boot:spring-boot-starter-webclient'    // outbound HTTP adapters (§9)
    implementation 'org.springframework.boot:spring-boot-starter-validation'
    implementation 'org.springframework.boot:spring-boot-starter-actuator'
    implementation 'org.springframework.boot:spring-boot-starter-security-oauth2-resource-server'   // JWT verified locally (§6)
    implementation 'org.springframework.boot:spring-boot-starter-data-r2dbc'
    implementation 'org.springframework.boot:spring-boot-starter-liquibase'   // runs over JDBC beside R2DBC
    implementation 'org.springframework.boot:spring-boot-starter-zipkin'      // Micrometer Tracing (Brave) + Zipkin
    implementation libs.mapstruct
    annotationProcessor libs.mapstruct.processor
    annotationProcessor libs.lombok.mapstruct.binding   // Lombok's getters exist before MapStruct reads them
    testAnnotationProcessor libs.mapstruct.processor
    implementation libs.springdoc.webflux
    implementation libs.resilience4j.reactor
    implementation libs.resilience4j.circuitbreaker
    implementation libs.logstash.encoder
    implementation libs.java.uuid.generator   // UUIDv7 ids (§9)
    runtimeOnly 'org.postgresql:r2dbc-postgresql'
    runtimeOnly 'org.postgresql:postgresql'          // Liquibase runs over JDBC

    testImplementation 'org.springframework.boot:spring-boot-starter-webflux-test'
    testImplementation 'org.springframework.boot:spring-boot-starter-security-test'   // mockJwt() in @WebFluxTest
    testImplementation 'org.mockito:mockito-junit-jupiter'
    testImplementation 'org.assertj:assertj-core'
    testImplementation libs.archunit
}

// MapStruct (GUIDE §9, decided: D9): a target field nobody maps fails the compile; mappers are beans.
tasks.withType(JavaCompile).configureEach {
    options.compilerArgs.addAll([
        '-Amapstruct.unmappedTargetPolicy=ERROR',
        '-Amapstruct.defaultComponentModel=spring'
    ])
}

apply from: rootProject.file('gradle/integration-test-suite.gradle')

// Domain and DTO files carry no @Data, @Setter or @NoArgsConstructor (GUIDE §5, decided: D5).
tasks.register('checkstyleDomain', Checkstyle) {
    description = 'Checks domain/ and dto/ sources against config/checkstyle/domain-checkstyle.xml.'
    configFile = rootProject.file('config/checkstyle/domain-checkstyle.xml')
    source = sourceSets.main.allJava.matching { include '**/domain/**', '**/dto/**' }
    classpath = files()
    checkstyleClasspath = configurations.checkstyle
    maxWarnings = 0
    ignoreFailures = false
    reports {
        xml.required = false
        html.required = false
    }
}

tasks.named('check') {
    dependsOn 'checkstyleDomain'
}

// Excluded from coverage, as in the source repos: wiring, data shapes and the shared base layer.
def jacocoExcludes = [
    '**/config/**',
    '**/dto/**',
    '**/entity/**',
    '**/*Application.class',
    '**/exception/**',
    '**/core/base/**',
    '**/core/util/**'
]

// Coverage counts every suite the build runs: persistence adapters are proved by the
// integrationTest suite, so a unit-only count reads them as 0% however well they are tested.
def jacocoExecutionData = fileTree(layout.buildDirectory.dir('jacoco')).include('*.exec')

jacocoTestReport {
    dependsOn tasks.named('test')
    mustRunAfter tasks.named('integrationTest')
    executionData.setFrom(jacocoExecutionData)
    reports {
        xml.required = true
        html.required = true
    }
    afterEvaluate {
        classDirectories.setFrom(files(classDirectories.files.collect { fileTree(dir: it, exclude: jacocoExcludes) }))
    }
}

jacocoTestCoverageVerification {
    dependsOn jacocoTestReport, tasks.named('integrationTest')
    executionData.setFrom(jacocoExecutionData)
    violationRules {
        rule { limit { counter = 'LINE';   minimum = 0.70 } }   // floor; only goes up
        rule { limit { counter = 'BRANCH'; minimum = 0.50 } }
    }
    afterEvaluate {
        classDirectories.setFrom(jacocoTestReport.classDirectories)
    }
}

tasks.named('check') {
    dependsOn jacocoTestCoverageVerification
}
```

New services start on Spring Boot 4.1.3, Gradle 9.9.2 and Java 21 (decided: D15); existing
services stay on the version they run until they are migrated on purpose. Boot 4 splits its
auto-configuration into modules, so each technology has its own starter:
`spring-boot-starter-liquibase` (Liquibase runs over its own JDBC connection beside R2DBC),
`spring-boot-starter-webclient` (outbound HTTP, §9), `spring-boot-starter-zipkin` (Micrometer
Tracing with Brave), and `spring-boot-starter-webflux-test` for `@WebFluxTest` and
`@AutoConfigureWebTestClient`.

JaCoCo excludes wiring, data shapes and the shared base layer, as the source repos do, and
counts **both** suites: persistence adapters are proved by the integration suite, so a
unit-only count reads them as 0% however well they are tested.

The Gradle version is pinned by the wrapper (`gradle/wrapper/gradle-wrapper.properties`,
`distributionUrl` …`gradle-9.9.2-bin.zip`); nobody builds with a locally installed Gradle.

In a single-module repo the root `build.gradle` holds both halves: the `subprojects {}`
content at top level plus the service's dependencies.

### Version catalog

Every version that the Boot BOM does not manage lives in `gradle/libs.versions.toml`. Build
files never type a version; they say `libs.testcontainers.postgres`.

```toml
# gradle/libs.versions.toml: one version per library, every repo (GUIDE §2, P4).
# New services start on these (decided: D15); bump them here only. Each version was the latest
# release on Maven Central / the Gradle plugin portal on 2026-11-21, except Spring Boot, held at
# the newest 4.1 patch, and springdoc, held at the 3.1 line that targets Boot 4.1.
[versions]
spring-boot                 = "4.1.3"
spring-dependency-management = "1.1.7"
spotless                    = "8.12.0"
sonarqube                   = "7.6.0.18749"
checkstyle                  = "14.4.0"
testcontainers              = "2.0.5"
mapstruct                   = "1.6.3"
lombok-mapstruct-binding    = "0.2.0"
springdoc                   = "3.1.1"
archunit                    = "1.5.1"
wiremock                    = "3.13.2"
logstash                    = "9.0"
resilience4j                = "2.4.0"
java-uuid-generator         = "5.2.0"

[libraries]
mapstruct                   = { module = "org.mapstruct:mapstruct",                             version.ref = "mapstruct" }
mapstruct-processor         = { module = "org.mapstruct:mapstruct-processor",                   version.ref = "mapstruct" }
lombok-mapstruct-binding    = { module = "org.projectlombok:lombok-mapstruct-binding",          version.ref = "lombok-mapstruct-binding" }
springdoc-webflux           = { module = "org.springdoc:springdoc-openapi-starter-webflux-ui",  version.ref = "springdoc" }
resilience4j-reactor        = { module = "io.github.resilience4j:resilience4j-reactor",         version.ref = "resilience4j" }
resilience4j-circuitbreaker = { module = "io.github.resilience4j:resilience4j-circuitbreaker",  version.ref = "resilience4j" }
logstash-encoder            = { module = "net.logstash.logback:logstash-logback-encoder",      version.ref = "logstash" }
testcontainers-postgres     = { module = "org.testcontainers:testcontainers-postgresql",        version.ref = "testcontainers" }
testcontainers-junit        = { module = "org.testcontainers:testcontainers-junit-jupiter",     version.ref = "testcontainers" }
testcontainers-r2dbc        = { module = "org.testcontainers:testcontainers-r2dbc",             version.ref = "testcontainers" }
archunit                    = { module = "com.tngtech.archunit:archunit-junit5",                version.ref = "archunit" }
wiremock                    = { module = "org.wiremock:wiremock-standalone",                    version.ref = "wiremock" }
java-uuid-generator         = { module = "com.fasterxml.uuid:java-uuid-generator",             version.ref = "java-uuid-generator" }

[plugins]
spring-boot                  = { id = "org.springframework.boot",        version.ref = "spring-boot" }
spring-dependency-management = { id = "io.spring.dependency-management", version.ref = "spring-dependency-management" }
spotless                     = { id = "com.diffplug.spotless",           version.ref = "spotless" }
sonarqube                    = { id = "org.sonarqube",                   version.ref = "sonarqube" }
```

An old repo with typed versions migrates to the catalog when its build is next touched.

### The integrationTest suite

Unit tests and integration tests are separate suites. `./gradlew test` is fast and needs no
Docker; `./gradlew check` (and so `./gradlew build`) runs both.

```groovy
// The integrationTest suite (GUIDE §2, §11; P3). Unit tests stay fast and Docker-free;
// `check` (and so `build`) runs both. Sources: src/integrationTest/java, src/integrationTest/resources.
// A script applied with `apply from:` cannot use the generated `libs` accessors, so the catalog
// is looked up by name.
def catalog = project.extensions.getByType(VersionCatalogsExtension).named('libs')
testing {
    suites {
        test {
            useJUnitJupiter()
        }
        integrationTest(JvmTestSuite) {
            dependencies {
                implementation project()
                implementation 'org.springframework.boot:spring-boot-starter-test'
                implementation 'org.springframework.boot:spring-boot-starter-webflux-test'
                implementation 'io.projectreactor:reactor-test'
                implementation 'org.springframework.boot:spring-boot-starter-security-test'
                implementation 'org.liquibase:liquibase-core'
                implementation 'org.postgresql:postgresql'
                implementation catalog.findLibrary('testcontainers-postgres').get()
                implementation catalog.findLibrary('testcontainers-junit').get()
                implementation catalog.findLibrary('testcontainers-r2dbc').get()
                implementation catalog.findLibrary('wiremock').get()
                compileOnly 'org.projectlombok:lombok'
                annotationProcessor 'org.projectlombok:lombok'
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

// The suite compiles against the service itself (project()) and must also see the service's own
// dependencies (WebFlux, R2DBC, validation), which `implementation project()` does not pass on.
// Declared after the suite: the suite creates these configurations (Gradle 9 refuses them earlier).
configurations {
    integrationTestImplementation.extendsFrom implementation
    integrationTestRuntimeOnly.extendsFrom runtimeOnly
}


tasks.named('check') {
    dependsOn testing.suites.integrationTest   // never removed from check
}
```

`integrationTestImplementation.extendsFrom implementation` comes after the `testing {}` block:
the suite creates those configurations, and Gradle 9 refuses to declare them earlier. It lets the suite see the service's own
dependencies (WebFlux, R2DBC); `implementation project()` alone does not pass them on, and
`spring-boot-starter-test` is declared again because suites do not inherit test dependencies.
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
- **Enforced** JaCoCo verification (line 70%, branch 50%, unit and integration suites together) is part of `check` (§12).
- **Convention** New services use the versions in the kit's catalog: Spring Boot 4.1.3, Gradle 9.9.2 through the wrapper, Java 21. (decided: D15)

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
    public IWebFilter iWebFilter(Clock clock, RequestLogProperties properties) {
        return new IWebFilter(clock, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public ContextPropagationConfig contextPropagationConfig() {
        return new ContextPropagationConfig();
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
   `AutoConfiguration.imports` and registers the filter, the context propagation and the
   exception handler. To replace one, declare your own bean of that type; to drop the starter, set
   `elioo.web.enabled=false`.
2. **Direct calls.** Plain imports from `core-commons`: `throw new AppException(…)`,
   `Ids.newId()`, `ApiResponse.created(…)`. Ordinary Java classes, no Spring.
3. **Injected beans behind the service's own port.** A vendor wrapper (for example
   `llm-client`) exposes an interface bean. Only the service's `adapter/out` injects it,
   behind a port the service owns. The domain and the service layer never see a shared
   vendor type.

### How the jar arrives

- **Same repo:** `implementation project(':shared:web-starter')`. `bootJar` copies it into
  `BOOT-INF/lib`; every service builds against the current code.
- **Another repo:** published to the team's package registry (private GitHub Packages for
  elioo) and pinned, for example `com.elioo.shared:web-starter:1.2.0`. Nothing changes in a
  service until it bumps the version. To work on a library and a service together, the
  service's `settings.gradle` adds `includeBuild '../shared-libs'` locally: Gradle substitutes
  the source for the published jar, and nobody publishes a snapshot to try a change.

### Changing what a library does in one service

In this order (decided: D3):

1. **A property.** The library exposes `elioo.<module>.*` for every choice a service might make
   differently. The request filter is the example: a service that logs more paths, or none,
   sets `elioo.web.request-log.skip-paths` or `elioo.web.request-log.enabled`, and writes no code.
2. **An extension point.** Where behaviour, not a value, differs, the library calls an interface
   bean the service may provide (`TokenRevocationCheck` in strict mode, §6).
3. **Replacing a bean**, last. `@ConditionalOnMissingBean` lets a service declare its own bean of
   the type, but it then owns a copy that drifts from the library. It is an escape hatch: the
   class says why and links a ticket to add the property or extension point, with a date.

### Publishing a library: ten steps

1. The change has a ticket and a test in the library, including an `ApplicationContextRunner`
   test of the auto-configuration for every property it adds.
2. The version follows semver: a patch fixes, a minor adds, a major breaks.
3. Nothing breaks in a minor. A property or bean being removed is deprecated for one minor
   version first, with a WARN at startup when it is used.
4. A `java-platform` BOM module pins every library at a matching version, so a service imports
   one BOM, not five versions.
5. The changelog says what changed and, for a deprecation, what to use instead.
6. The library's own build is green: unit, auto-configuration tests, Checkstyle, Spotless.
7. CI publishes from a tag (`v1.3.0`) with `maven-publish`; nobody publishes from a laptop.
8. The release is announced in the team channel with the changelog.
9. Renovate (or the equivalent) opens the bump in every service; each service's own build is
   the test of the new version.
10. A major version keeps the previous major on security fixes for 90 days.

**Team policy**

| Topic | Rule |
|---|---|
| Who changes a library | Anyone, through a reviewed merge request with a test; one library owner approves |
| What goes in | Infrastructure two services need; never business logic, never secrets |
| Breaking changes | Only in a major, announced a sprint ahead, with a migration note |
| Local work | `includeBuild`; no snapshot publishing |
| A service needs a change now | The service uses the escape hatch (step 3 above) with a ticket; the library adds the property in its next minor |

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
| `web-starter` | `IWebFilter`, `ContextPropagationConfig`, `GlobalExceptionHandler`, `core/security` |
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
- **Convention** Same repo: `implementation project(':shared:<module>')`; another repo: a pinned version from the team's package registry (GitHub Packages); `includeBuild` for local work on both.
- **Convention** A service changes library behaviour by property, then extension point; replacing a library bean is a dated escape hatch with a ticket. (decided: D3)
- **Convention** A library is published in ten steps: test with `ApplicationContextRunner`, semver, deprecate before removing, BOM, changelog, green build, publish from a CI tag, announce, Renovate bumps, security fixes for the previous major. (decided: D3)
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
│   │   │                                OwnedEntity, OwnedRepository, OwnedRepositoryCustom,
│   │   │                                OwnedRepositoryCustomImpl, DynamicCriteriaBuilder
│   │   ├── config/                      ClockConfig, AuditingConfig, LoggingConfig, WebClientConfig,
│   │   │                                R2dbcConfig, TransactionalConfig, JacksonConfig, OpenApiConfig
│   │   ├── filters/                     IWebFilter, TraceIds, RequestLogProperties, MDCKeys, HeaderNames
│   │   ├── logging/                     ContextPropagationConfig
│   │   ├── security/                    SecurityConfig, Caller, CallerArgumentResolver, … (§6)
│   │   ├── response/                    ApiResponse, ApiMeta, ProblemDetail, PaginationMeta
│   │   ├── validation/                  ErrorCode, constraint/, rules/, validator/
│   │   ├── util/                        PiiMasker, Ids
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
| `core/base/` | `BaseDomain`, `BaseEntity`, `OwnedEntity` markers; `GenericRepository`, `GenericRepositoryCustom`, `BaseRepositoryCustomImpl` (live-row reads, criteria, paging, update by id); `OwnedRepository`, `OwnedRepositoryCustom`, `OwnedRepositoryCustomImpl` (the same, always with the owner); `DynamicCriteriaBuilder` with an allow-list (§9) | `BaseService`, `BaseUseCase`, `BaseController`, a base adapter or port, `updateByFilter` |
| `core/config/` | Spring wiring: `ClockConfig` (the one `Clock`, §5), `AuditingConfig` (§9), `LoggingConfig` (§7), `WebClientConfig`, `R2dbcConfig`, `TransactionalConfig`, `JacksonConfig`, `OpenApiConfig` | `@Transactional`; feature beans |
| `core/filters/` | `IWebFilter` (timing headers, MDC, one request line and one response line, §7), `MDCKeys`, `HeaderNames` (string constants, so annotations can use them) | Header values in logs |
| `core/response/` | `ApiResponse` (the one envelope), `ApiMeta`, `ProblemDetail` (RFC 9457), `PaginationMeta` (§8) | A second envelope |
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
| `domain/{{Feature}}.java` | The framework-free model, always valid: `create(…)` applies the rule, `restore(…)` rebuilds a stored row, getters only, `toString()` prints the id (§5). No suffix. | `@Getter` only from Lombok; no setter, no public constructor; no Spring, Jakarta, R2DBC or adapter type |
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
| `adapter/out/persistence/repository/{{Feature}}R2dbcRepository.java` | `OwnedRepository` (an owned entity) or `GenericRepository` (no owner) plus queries the criteria cannot express | No logging; every hand-written query filters `deleted_at IS NULL` and the owner |
| `adapter/out/persistence/mapper/{{Feature}}EntityMapper.java`, `application/mapper/{{Feature}}ResponseMapper.java` | MapStruct mappers (§9) | → domain only through `restore(…)`/`create(…)` |
| `adapter/out/persistence/repository/{{Feature}}R2dbcRepositoryImpl.java` | The custom fragment, `extends OwnedRepositoryCustomImpl` naming the owner property (or `BaseRepositoryCustomImpl`); the exact `{Name}Impl` name is required or the context does not start | |
| `adapter/out/api/{{Remote}}ClientAdapter.java` | Outbound HTTP: implements a `*ClientPort`; `adapter/out/api/client/` holds the `WebClient` calls, `adapter/out/api/dto/` the wire shapes with `toDomain()` (§9) | |
| `adapter/in/router/`, `adapter/in/handler/` | Only in a functional repo (§6) | Both styles in one service |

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
| `*Entity` | `adapter/out/persistence/entity` | `@Table`, `Persistable<UUID>`, `isNew()` = `createdAt == null` |
| `*R2dbcRepository` + `*R2dbcRepositoryImpl` | `adapter/out/persistence/repository` | `OwnedRepository` or `GenericRepository` plus a fragment named exactly `{Name}Impl` |
| `*Router` / `*Handler` | `adapter/in/router` / `adapter/in/handler` | Functional repos only (§6) |
| `*EntityMapper` | `adapter/out/persistence/mapper` | MapStruct interface: domain → entity, and entity → domain through `restore(…)` (§9) |
| `*ResponseMapper` | `application/mapper` | MapStruct interface: domain → response DTO (§9) |
| no suffix | `domain` | The framework-free model: `VitalSign`, not `VitalSignDomain` |
| `*Config` / `*Util` | `core/config` / `core/util` | Spring configuration / static helpers |

Method names on a use case say who acts on what: `recordOwn`, `listOwn`, `findForDoctor`.
Constants are `UPPER_SNAKE_CASE`; error codes are domain-prefixed (`VITAL_VALUE_SHAPE_INVALID`).

### Never

- A version suffix on a class (`…V2`). The package or the path says the version.
- A mapper outside the two places above, or a hand-written mapping MapStruct could write.
  ModelMapper is not used: it maps by reflection at run time, so a dropped field is silent.
- `.block()` (or `.blockFirst()`, `.blockLast()`) outside tests.
- Package names with `_` or capitals.

### Dependency direction

```
adapter/in ──▶ application/port/in ◀── application/service ──▶ application/port/out ◀── adapter/out
                                              │
                                              ▼
                                           domain
```

- `domain` imports no Spring, Jakarta, R2DBC, MapStruct or adapter type.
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
        return new VitalSign(null, patientId, type, value, …);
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

Ids are `UUID` in Java from the domain outward. Reactive end to end: `Mono`/`Flux` from
controller to repository.

`ArchitectureTest` (kit: `kit/src/test/java/{{rootPath}}/ArchitectureTest.java`) checks the
layer and suffix rules on every build.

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

    private final VitalSignPersistencePort vitalSignPersistencePort;
    private final Clock clock;

    // … .createdAt(Instant.now(clock)) …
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

### Rules

- **Enforced** Each suffix lives only in its package (table above) (ArchitectureTest).
- **Enforced** `domain` depends on no Spring, Jakarta, R2DBC, MapStruct or `adapter` type (ArchitectureTest).
- **Enforced** `application` depends on no `adapter` (ArchitectureTest).
- **Enforced** `application` depends on no `org.springframework.web` or `org.springframework.http` type (`ArchitectureTest.application_is_free_of_web_types`). (decided: D7)
- **Enforced** Domain classes have no public setter and no public no-argument constructor (`domain_has_no_public_setters`, `domain_has_no_public_no_arg_constructor`); `domain/` and `dto/` files import no `@Data`, `@Setter` or `@NoArgsConstructor` (`checkstyleDomain`). (decided: D5)
- **Enforced** Every non-static domain field is `final` (`domain_fields_are_final`). (accepted: P22)
- **Enforced** Only `..adapter.out.persistence..` calls a domain `restore(…)` (`domain_restore_only_from_persistence`). (accepted: P22)
- **Enforced** DTOs in `port/in/dto` are records (`dtos_are_records`). (decided: D5)
- **Enforced** No class uses another slice's `domain`; slices share use cases and DTOs (`slices_share_dtos_not_domain`). (decided: D16)
- **Convention** A domain object's `toString()` prints its id only. (decided: D5)
- **Convention** L1 always-valid is mandatory; a rule about the data is a domain method (L2) wherever one exists; L3 is opt-in. (decided: D6)
- **Enforced** No blocking call outside tests: `.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()` (Checkstyle; violation fixtures `checkstyle_block_*`).
- **Convention** Domain classes carry no suffix; no class carries a version suffix.
- **Convention** Mappers are MapStruct interfaces: `*EntityMapper` in `adapter/out/persistence/mapper`, `*ResponseMapper` in `application/mapper`. (decided: D9)
- **Convention** Another slice is called only through its `*UseCase`.
- **Convention** Controllers and use cases return DTOs, never domain objects. (decided: D16)
- **Convention** Lombok by layer: `@Getter` on domain classes, none on records, `@Data @NoArgsConstructor @AllArgsConstructor` on entities, `@RequiredArgsConstructor` + `private final` on beans, `@Slf4j` on classes with logic; never field injection. (decided: D5)
- **Convention** Time types by job: `Instant`/`timestamptz` for moments, `LocalDate` for dates, `LocalTime` for times of day, `LocalDateTime` only with a stored `ZoneId`. (decided: D2)
- **Enforced** No no-argument `now()`, `System.currentTimeMillis()`, `Clock.systemUTC()`, `Clock.systemDefaultZone()` or `new Date()` outside `core.response` and `core.config`; time comes from the injected `Clock` (`ArchitectureTest.no_clock_free_now`). (decided: D2, accepted: P16, P29)
- **Convention** Ids are `UUID` in Java.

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
  `admin`), and the service checks it: a route under `doctor` needs the `DOCTOR` role (see
  "Security" below). An endpoint anyone may call without a token, such as registration, goes under
  `public`: `/api/v1/user/public/register`. A resource two roles use gets a path under each.
- The caller is a `Caller` parameter (`@Parameter(hidden = true) Caller caller`): the verified
  token's subject and roles, resolved by the kit (see "Security" below). It is passed to the
  use case. Identity never comes from a path, a body or a header the client sets.
- `@Valid @RequestBody` on every body; `@RequestParam`/`@PathVariable` typed (enums, not
  strings).
- The result is wrapped in `ApiResponse` (`created`, `ok`, with `PaginationMeta` for
  lists) and returned as `Mono<ResponseEntity<ApiResponse<T>>>` (§8).
- `@Tag` on the class, `@Operation` on every method, `@Parameter` on headers, `@Schema` on
  DTO record components.
- Class Javadoc lists the endpoints and says the caller is the verified token's subject.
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
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody RecordVitalSignRequestDto request) {

        log.debug("POST /patient/vitals type={}", request.type());

        return useCase.recordOwn(caller, request)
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
            @Parameter(hidden = true) Caller caller,
            @RequestParam("type") VitalType type) {

        log.debug("GET /patient/vitals type={}", type);

        return useCase.listOwn(caller, type)
            .collectList()
            .map(readings -> ResponseEntity.ok(
                ApiResponse.ok(readings, "Vital signs retrieved successfully", PaginationMeta.single(readings.size()))));
    }
}
```

Template: `templates/main/adapter/in/controller/{{Feature}}Controller.java`.

### Security

Three questions, all answered in every service (decided: D4, accepted: P20):

1. **Who are you?** The service verifies the JWT itself: Spring's resource server checks the
   signature against the issuer's public keys (fetched once and cached), the expiry, the issuer
   and the audiences. No call to the auth server per request: that is the point of a JWT.
2. **May you touch this record?** Verifying the token says nothing here. Broken object level
   authorization (another user's id in the path) is number one in the OWASP API Top 10, and the
   most important check for health data. It is the service's job, on every read and write:
   - identity comes from the token, never from the path or body for one's own data
     (`/patients/me/profile`, not `/patients/{userId}/profile`);
   - every query that serves a caller includes the owner (`findLiveByIdAndOwner(id,
     patientId)`), instead of fetching first and checking after; an owned entity's repository
     has no way to read or update by id alone (§9, accepted: P21);
   - someone else's record answers **404, not 403**, so its existence is not revealed;
   - every endpoint that takes an id has a test "another user's id gives 404", in both
     directions (the template's `otherCallerGets404ForTheSameId` and `ownerReadsOwnRecord`).
   Product rules (who may edit a patient's name) are product decisions, applied in one policy
   method per aggregate.
3. **May your role call this route?** The service checks it, in its own security chain, before
   any controller runs; a gateway may check as well, as a second layer. `elioo.security.roles`
   lists the role segments the service's routes use (`patient,doctor`). Each becomes a matcher:
   `/api/*/*/doctor/**` needs `hasRole("DOCTOR")`, the token's `roles` claim holding `DOCTOR`.
   `/api/*/*/public/**` needs no token. **Everything else is denied** (403), so a route under a
   role nobody listed cannot be reached by accident; and `RouteRoleCheck` refuses to **start** a
   service with such a route, naming it, so it never gets that far. A public route takes no
   `Caller`: there is none.

`core/security/SecurityConfig` builds the one chain from `elioo.security.mode`:

| `elioo.security.mode` | For | What runs |
|---|---|---|
| `standard` (default) | production | JWT verified locally; record-level checks; access tokens short (5 minutes) |
| `strict` | payments, admin actions, health record exports | `standard` plus a `TokenRevocationCheck` bean on every request; the app refuses to start without one |
| `trust-gateway` | demos and PoCs on a network nobody else can reach | the gateway's identity header (`elioo.security.identity-header`, default `x-identity`) and roles header (`elioo.security.roles-header`, default `x-roles`, comma-separated); a WARN at startup |

```properties
elioo.security.roles=patient,doctor      # every role segment the routes use; "public" is implied
```

- Health, info, the API docs and `public` routes are open; a role route needs its role; every
  other request is denied.
- The issuer and the audience are Spring Boot's own properties, from the environment:
  `spring.security.oauth2.resourceserver.jwt.issuer-uri` and `.audiences` (`JWT_AUDIENCE`). In
  `standard` and `strict` the app **refuses to start without an audience**: without it, a token the
  same issuer minted for any other service would pass. Locally the mock issuer puts `default` in
  `aud`, and `application-local.properties` expects it. Roles come from the `roles` claim
  (`elioo.security.roles-claim`).
- A token must name its caller: one without a `sub` is 401. The subject is the `userId` on every
  log line and the auditor of every write.
- Refusals answer in the envelope: 401 `AUTH_REQUIRED` (no token, bad signature, expired, wrong
  issuer or audience, no subject, revoked), 403 `AUTH_FORBIDDEN`, and 503 `DOWNSTREAM_UNAVAILABLE`
  when the issuer or the revocation store cannot be reached (the token may be fine; a 401 would
  send a client into a re-login loop). Nothing in the security chain answers with Boot's own error
  body or logs the request's query string.
- Origin or CORS checks are not security for an API: browsers enforce them, Postman and scripts
  do not. mTLS proves the caller is one of our services, not who the user is; it is
  infrastructure (a service mesh), not application code.

**Your day as a developer**

| Activity | How | Needs a server? |
|---|---|---|
| Unit tests | Use cases take a `Caller`; the test builds one: `new Caller("user-a", Set.of("PATIENT"))` | no |
| Controller tests | `@WebFluxTest` + `webTestClient.mutateWith(mockJwt().jwt(j -> j.subject("user-a")).authorities(new SimpleGrantedAuthority("ROLE_PATIENT")))` (`spring-boot-starter-security-test`) | no |
| Integration tests | Real signed tokens: `headers.setBearerAuth(TestJwts.token("user-a", "DOCTOR"))`; `TestSecurityConfig` verifies them with the test key | the Postgres container only |
| Running locally | `docker compose up` starts Postgres and **mock-oauth2-server**, a real OIDC issuer that signs a token for any subject; `application-local.properties` points the issuer at it | the mock, in Docker |
| Postman, curl, debugging | fetch a token from the mock (below), send it as `Authorization: Bearer …`; breakpoints work as before | the mock |

```bash
curl -s -X POST localhost:8090/default/token \
  -d grant_type=client_credentials -d client_id=user-a -d client_secret=any -d role=PATIENT \
  | jq -r .access_token      # role= puts "roles": ["PATIENT"] in the token (the compose file's JSON_CONFIG)
```

Kit: `core/security/` (`SecurityConfig`, `SecurityMode`, `SecurityProperties`, `Caller`,
`CallerArgumentResolver`, `CallerWebConfig`, `SecurityErrorWriter`, `TokenRevocationCheck`,
`TrustGatewayAuthenticationConverter`, `RouteRoleCheck`); tests `SecurityIntegrationTest`,
`RouteRoleCheckIntegrationTest`, `RouteRoleCheckTest`,
`StrictModeIntegrationTest`, `TrustGatewayModeIntegrationTest`, `IssuerDownIntegrationTest`,
`JwtValidationIntegrationTest` (Boot's own decoder against a key set served by WireMock: wrong
audience and wrong issuer are 401), `StrictModeStartupTest`.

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
- Errors go through the same `GlobalExceptionHandler` as in a controller repo: the
  `@RestControllerAdvice` handles an error a handler *signals* in its `Mono` (seen on Boot 3.4
  and 4.1). An exception **thrown** before the `Mono` exists skips it, and Boot answers 500 with
  its own body: parse path variables and query parameters inside the chain
  (`Mono.fromCallable(() -> parseId(request.pathVariable("id")))`), never before it.
- API docs go in `@RouterOperations` on the router bean.
- Identity, logging and envelope rules are the same as for a controller.

Templates: `templates/functional/adapter/in/router/{{Feature}}Router.java`,
`templates/functional/adapter/in/handler/{{Feature}}Handler.java`.

### Rules

- **Enforced** `*Controller` classes live only in `adapter.in.controller` (ArchitectureTest).
- **Convention** New services and slices use `@RestController`; One style per service, and a functional repo stays functional.
- **Convention** Paths are `/api/v<n>/<service>/<role>/<resource>`; endpoints without a token go under `public`.
- **Enforced (kit)** Every request except health, info, API docs and `public` routes needs a caller; in `standard` and `strict` the service verifies the JWT itself (`SecurityIntegrationTest`). (decided: D4)
- **Enforced (kit)** A route under a role segment needs that role; anything else is denied (`SecurityIntegrationTest`: a patient token on a doctor route is 403). (accepted: P20)
- **Enforced (kit)** The service does not start with a route under a role segment `elioo.security.roles` does not list (`RouteRoleCheck`; violation fixture `route_role_not_configured`). (accepted: P20)
- **Convention** Someone else's record is 404, not 403: the owner is in the query, and each endpoint that takes an id has the "another user's id gives 404" test in both directions (the templates carry it). The owner in the query is enforced (§9, P21); answering 404 rather than 403 is not. (decided: D4)
- **Convention** The caller is a `Caller` (controller parameter, or `CallerArgumentResolver.from(request)` in a functional handler), passed to the use case; identity never comes from a path, body or client-set header. (decided: D4)
- **Convention** `elioo.security.mode` is `standard` in production, `strict` where revocation must be immediate, `trust-gateway` only for demos and PoCs. (decided: D4).
- **Convention** Every request body is `@Valid`; every response is an `ApiResponse` inside `ResponseEntity`.
- **Convention** `@Tag`, `@Operation`, `@Parameter` and `@Schema` document every endpoint.
- **Convention** Controllers log at DEBUG only (entry, outcome, `ErrorCodes.of(e)` on failure) and hold no business rule.
- **Convention** Functional repos: `adapter/in/router` + `adapter/in/handler`, `RouteNames` constants, literal paths before `{variable}` paths, group checks in `.before(…)`, an injected `Validator`, errors through `GlobalExceptionHandler` (signalled, never thrown), docs in `@RouterOperations`.

## 7. Logging

Log a lot, at the right level. Every layer logs every outcome; only the place where a thing
is decided or fails logs above DEBUG. Production at INFO shows one line per event; DEBUG
shows its whole path.

### Levels

| Level | Use for | Example |
|---|---|---|
| INFO | State changes and outcomes an operator would ask about | `Vital sign recorded: id={}, patientId={}, type={}` |
| WARN | A rejected or unresolvable request that is not a system fault, logged where the rejection is decided | `Patient not found for the caller: userId={}` |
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
public Mono<VitalSignResponseDto> recordOwn(Caller caller, RecordVitalSignRequestDto request) {
    log.debug("Recording vital sign: type={}", request.type());

    return resolvePatient(caller)
            .flatMap(patient -> {
                VitalSign reading;
                try {
                    reading = VitalSign.create(patient.id(), request.type(), request.value());   // the rule, §5
                } catch (AppException e) {
                    log.warn("Vital sign rejected: patientId={}, type={}, code={}",
                            patient.id(), request.type(), e.getErrorCode());
                    return Mono.<VitalSign>error(e);
                }
                return vitalSignPersistencePort.create(reading);
            })
            .map(responseMapper::toDto)
            .doOnSuccess(saved -> log.info("Vital sign recorded: id={}, patientId={}, type={}",
                    saved.id(), saved.patientId(), saved.type()))
            .doOnError(e -> log.debug("Recording vital sign failed: type={}, error={}",
                    request.type(), ErrorCodes.of(e)));
}

/** caller -> patient. A miss is a rejected request (WARN), not a system fault. */
private Mono<PatientRefDto> resolvePatient(Caller caller) {
    return patientUseCase.findByIdentity(caller.userId())
            .switchIfEmpty(Mono.defer(() -> {
                log.warn("Patient not found for the caller: userId={}", caller.userId());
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
  INFO  IWebFilter                   Request received: POST /api/v2/health-record/patient/vitals headers=[authorization, content-type, trace-id] contentType=application/json
· DEBUG VitalSignController          POST /patient/vitals type=BLOOD_PRESSURE
· DEBUG VitalSignService             Recording vital sign: type=BLOOD_PRESSURE
· DEBUG VitalSignPersistenceAdapter  Vital sign persisted: id=3f9c…
  INFO  VitalSignService             Vital sign recorded: id=3f9c…, patientId=8d2c…, type=BLOOD_PRESSURE
· DEBUG VitalSignController          POST /patient/vitals done: status=201 CREATED
  INFO  IWebFilter                   Response sent: 201 CREATED in 44 ms

404 unknown patient
  WARN  VitalSignService             Patient not found for the caller: userId=7c1e…   (decided here)
· DEBUG VitalSignService             Recording vital sign failed: type=PULSE, error=PATIENT_NOT_FOUND
· DEBUG VitalSignController          POST /patient/vitals failed: error=PATIENT_NOT_FOUND
  WARN  GlobalExceptionHandler       Application error at /api/v2/health-record/patient/vitals: 404 PATIENT_NOT_FOUND

400 wrong shape
  WARN  VitalSignService             Vital sign rejected: patientId=8d2c…, type=BLOOD_PRESSURE, code=VITAL_VALUE_SHAPE_INVALID
· DEBUG …                            (passing lines, error=VITAL_VALUE_SHAPE_INVALID)
  WARN  GlobalExceptionHandler       Application error at …: 400 VITAL_VALUE_SHAPE_INVALID

500 database down
  ERROR VitalSignPersistenceAdapter  Vital sign insert failed: patientId=8d2c…
        io.r2dbc.postgresql…PostgresConnectionException: Connection refused  (the only stack trace, message kept, §7 below)
· DEBUG …                            (passing lines, error=DATABASE_ERROR)
  ERROR GlobalExceptionHandler       Application error at …: 500 DATABASE_ERROR      (no stack trace)
```

### Never in a log line

- Clinical values and free text (PHI): `value=120 secondaryValue=80`, `note="chest pain"`.
- Personal data in clear: a username, mobile number, email, name or national id. Log the
  database id instead; only where a value must appear, `piiMasker.mask(value)`.
- Tokens and credentials: `Authorization: Bearer …`, passwords, codes sent to users.
- Identity-header values and header maps (`request.getHeaders()`). Whose request it was is
  already on the line: `userId` (the token's subject, an opaque key) is in the MDC.
- Cached values.
- Whole objects: a domain object, entity or DTO passed to `{}`. Log its id instead
  (`patientId={}`); the field name says which id you mean.
- `e.getMessage()` copied into the line's text. Pass the exception itself as the last argument:
  its stack trace prints in full, message included, so the developer sees the whole error
  (D17 amended 2026-11-24). Where the code knows a message carries values, log what identifies
  the failure instead: a constraint violation is logged by constraint name and ids (P17).

Prompt and response bodies, OCR text and similar payloads are DEBUG at most, and only when
they hold no personal data.

### PiiMasker

`core/util/PiiMasker` is the one masker for logs, a bean (decided: D17). It masks **fully** by
default: `piiMasker.mask("01700000001")` is `****`. A project whose applicable law and hospital or
partner agreements allow it sets `elioo.logging.pii.visible-chars` (for example 2: `01****01`);
a value no longer than twice that stays fully masked. Prefer the id: a database key tells support
everything and a reader nothing. No local mask helpers; a partly shown value in an API response is
a wire contract, kept in its own method and never routed through `PiiMasker`.
Kit: `kit/src/main/java/{{rootPath}}/core/util/PiiMasker.java`.

### The request filter

`core/filters/IWebFilter` (a `WebFilter`, first in the chain) does three things per request:

1. Takes the client's `trace-id` header only if it is letters, digits and dashes, 64 at most
   (`TraceIds.acceptOrNew`); anything else (a newline that forges a log line) is replaced by a
   new id. Returns it in the response header.
2. Writes `Trace-Id`, `Method` and `Uri` into the Reactor context (see the next section).
3. Logs **one** request line at INFO with method, path, header names and content type, and
   **one** response line with status and duration. Header names only, never values.

Its behaviour changes through properties, not by replacing the filter (§3):

```properties
elioo.web.request-log.enabled=true
elioo.web.request-log.skip-paths=/actuator,/swagger-ui,/v3/api-docs,/webjars
```

### Context on every line, on every thread

Each log line carries, without anyone writing it (decided: D17, D18):

| MDC key | Set by |
|---|---|
| `traceId`, `spanId` | Micrometer Tracing (Brave); the W3C `traceparent` header is read automatically |
| `Trace-Id`, `Method`, `Uri` | `IWebFilter`, into the Reactor context |
| `userId` | `CallerContextFilter`, right after authentication: the token's subject, as it is. The issuer must use an opaque id as the subject; an email or phone number there would be personal data on every line |

`spring.reactor.context-propagation=auto` makes Reactor restore these around every signal on
whichever thread runs it, and put the previous values back afterwards, so nothing leaks to the
next request on that thread. `core/logging/ContextPropagationConfig` registers one Micrometer
`ThreadLocalAccessor` per key. This replaces `HooksConfig` and its hand-copied MDC map, which set
the MDC once per operator subscription and never cleared it: a line could carry another
request's trace id. Proved by `LogContextIntegrationTest`, which reads the log files: a line
logged on another thread has `userId` and both trace ids; 20 concurrent callers never see each
other's; work on a worker after a request finds no `userId`.

### logback-spring.xml

Three appenders, all on the root logger:

- `Console`: coloured pattern with app name, `spanId`, `traceId`, `Method`, `Uri`,
  `Trace-Id` and `userId`. Keep this format; log collectors parse it.
- `JsonFile`: `LogstashEncoder` to `${LOG_DIR}/app-json.log` with the MDC keys, rolling by
  hour and size (10 MB per file, 720 hourly archives: 30 days).
- `ErrorFile`: ERROR only, to `${LOG_DIR}/error.log`, rolling daily.

Logs go to these files **and** the console (decided: D13). A container's files vanish when it
restarts, so `LOG_DIR` is a mounted volume (the kit's `docker-compose.yml`, §12); each rolling set
is capped at `LOG_TOTAL_SIZE_CAP` (default `1GB`, `totalSizeCap`) so logs cannot fill the disk
(accepted: P18). The cap is per appender: `JsonFile` and `ErrorFile` together hold up to twice it.

Stack traces keep their exception messages, in all three appenders (`%ex` in the patterns, the
encoder's default in JSON). Tanvir amended D17 on 2026-11-24: "Developers must see everything
except PII. No exception can be cut. If that means an error prints PII, then be it, but I can't
lose important error info." So the code's own lines log ids, never values, and a known
value-carrying failure (a constraint violation) is logged by what identifies it (P17); a
message from a driver or library is printed as it is.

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
- **Enforced (kit)** Stack traces keep their class and message in every file appender, so no error detail is lost (`LogContextIntegrationTest` reads the files). (D17 amended 2026-11-24)
- **Convention** An error is logged once, with its exception, where the cause is caught; the handler logs status, code and path without a stack trace. (accepted: P9)
- **Convention** Never log PHI, personal data in clear, tokens, identity-header values, header maps, cached values or whole objects; log ids. (accepted: P11)
- **Convention** `PiiMasker` is the only masker for logs, fully masking by default; response masking is separate. (decided: D17)
- **Convention** The issuer's subject (`sub`, the `userId` on every line and in `created_by`) is an opaque id, never an email, phone number or username; the subject is logged as it is, not hashed. (accepted: P30)
- **Convention** The request filter logs one request line and one response line with header names only, never values. (accepted: P1)
- **Enforced (kit)** `traceId`, `Trace-Id` and `userId` reach every line on every thread through Boot's context propagation, and do not leak to the next request (`LogContextIntegrationTest`). (decided: D18)
- **Enforced (kit)** A client's trace id is kept only if it is letters, digits and dashes, 64 at most (`TraceIds`). (decided: D18)
- **Convention** logback has the `Console`, `JsonFile` and `ErrorFile` appenders, files on a mounted volume, each set capped by `totalSizeCap`; package levels come from the environment. (decided: D13, accepted: P18)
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

One `GlobalExceptionHandler` (`@RestControllerAdvice`, with no package restriction, so routing
errors with no handler reach it too) in `core/adapter/in/web/`. It maps `AppException`, `WebExchangeBindException` (Bean
Validation), `ConstraintViolationException`, `ServerWebInputException`, Spring's own
`ResponseStatusException` (no route 404, wrong method 405: the status is kept, never turned into
a 500), and a last-resort `Exception` → `INTERNAL_ERROR`. It logs WARN for 4xx and ERROR for 5xx with status, code and
path, never the message and never the stack trace (the cause was logged where it was caught).
The one exception is the last-resort `Exception` handler: an exception that reaches it was
caught and logged nowhere, so it logs ERROR with the exception there; the fix is to catch it
where it starts.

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

A functional repo uses the same `GlobalExceptionHandler`, as long as its handlers signal errors in the `Mono` (§6). An error raised in a filter, outside every handler, reaches the kit's `LastResortErrorHandler` (a `WebExceptionHandler` ahead of Boot's): the envelope, and a log line with the path only, never the query.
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
- `ProblemDetail` (RFC 9457, which replaced RFC 7807 with the same members): `type` (problem
  base URI + slug), `title`, `status`, `detail`, `instance` (the path), and two extension
  members, `code` (the `ErrorCode` name, or `HTTP_<status>` for Spring's own errors) and
  `timestamp` (an `Instant`, `…Z`).

The problem stays **inside** the envelope, with `Content-Type: application/json` (decided: D1).
Clients parse one shape and branch on `success` or the HTTP status. Spring's own errors (no
route 404, wrong method 405, unsupported media type 415, unreadable input 400) keep their status
and come back in the same envelope: `GlobalExceptionHandler` answers them, and
`spring.webflux.problemdetails.enabled=false` keeps Spring's plain problem+json bodies off.
Neither `detail` nor any other member ever echoes a value the client sent.

Kit: `ErrorResponseIntegrationTest` (404 and 405 in the envelope, nothing echoed) and
`GlobalExceptionHandlerTest`.

```json
{
  "success": true,
  "status": 201,
  "message": "Vital sign recorded successfully",
  "data": { "id": "3f9c1e0a-…", "patientId": "8d2c4f1e-…", "type": "BLOOD_PRESSURE", "unit": "mmHg",
            "measuredAt": "2026-11-18T08:30:00Z", "createdAt": "2026-11-18T10:42:07.151Z" },
  "meta": { "timestamp": "2026-11-18T10:42:07.156Z", "requestId": "9b2e41c07d3a", "version": "v1" }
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
    "timestamp": "2026-11-18T10:42:07.156Z"
  },
  "meta": { "timestamp": "2026-11-18T10:42:07.156Z", "requestId": "9b2e41c07d3a", "version": "v1" }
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
- **Convention** The handler logs WARN (4xx) or ERROR (5xx) with status, code and path; no message, no stack trace; only the last-resort handler logs the stack of an exception nothing caught. (accepted: P9)
- **Convention** Exception details carry ids, never personal data; a handler test asserts it. (accepted: P2)
- **Enforced** One `ApiResponse` envelope in `core.response` (ArchitectureTest); errors are an RFC 9457 `ProblemDetail` inside it, with `Content-Type: application/json`. (decided: D1)
- **Enforced (kit)** Spring's own errors keep their status and arrive in the envelope with code `HTTP_<status>`; no error body echoes a submitted value (`ErrorResponseIntegrationTest`). (decided: D1)
- **Convention** Compensation for outside side effects uses `Mono.usingWhen`, never `onErrorResume`.

## 9. Persistence

R2DBC on PostgreSQL. Reads are live-row only, writes go by id, and the database is reached
only from `adapter/out/persistence`.

### The base layer: what to build on

| Piece | Rule | Why |
|---|---|---|
| `OwnedRepository<E>` + `{Name}Impl extends OwnedRepositoryCustomImpl<E>` | Every entity whose rows belong to someone (`implements OwnedEntity`) | Every read and write names the owner; there is no `findLiveById(id)` or `update(id, …)` to reach another owner's row (accepted: P21) |
| `GenericRepository<E>` + `{Name}Impl extends BaseRepositoryCustomImpl<E>` | Entities with no owner (reference data, the owner table itself) | Reads, counts and paging are scoped to live rows in one place |
| `findLiveByIdAndOwner` / `selectOwnedByCriteria` / `countOwnedByCriteria` (owned); `selectByCriteria` / `countByCriteria` / `findLiveById` (not owned) | Every read the repository's own `@Query` methods do not cover; never `findAll()` or `findById()` | The inherited Spring Data reads skip the `deleted_at` filter |
| `updateOwned(id, ownerId, fields)` / `update(id, fields)` | Partial updates | Every key is resolved through the entity mapping; unknown keys, audit columns and the owner column are rejected; deleted rows are not touched |
| `DynamicCriteriaBuilder` | Filters that come from a request | Takes the endpoint's allow-list of keys; rejects any other key, the owner column included (accepted: P21) |
| A narrow, slice-specific port + hand-written adapter | Always | The port says what the slice does, nothing more |
| `BasePersistenceAdapter` / `BasePersistencePort` | Not in the kit. In an existing repo that has them: only for plain lookup tables | They expose a dozen operations, and their id lookup returned deleted rows |
| `BaseService` / `BaseUseCase` / `BaseController` | Never in a new slice | Business rules hidden in inherited hooks; generic endpoints with no authorisation |
| `updateByFilter` | Never; removed | Filter keys reached the SQL text unchecked, it updated deleted rows, and it was a mass update over HTTP |
| `SafeRepository<E>` (in `shared/db-starter`) | The target that replaces the rows above; built and proven first in a separate project | Unsafe methods are not in its API at all; allow-listed fields; live rows only; audit columns from context; a batch loader against N+1; statement-count tests |

Until `SafeRepository<E>` exists, the kit's `core/base/` is the base layer:

```java
// core/base/OwnedRepository.java: every read and write with its owner (accepted: P21)
@NoRepositoryBean
public interface OwnedRepository<T extends OwnedEntity>
        extends Repository<T, UUID>, OwnedRepositoryCustom<T> {

    <S extends T> Mono<S> save(S entity);
}

// core/base/OwnedRepositoryCustom.java
public interface OwnedRepositoryCustom<T extends OwnedEntity> {
    Mono<T> findLiveByIdAndOwner(UUID id, UUID ownerId);
    Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria, Pageable pageable);
    Flux<T> selectOwnedByCriteria(UUID ownerId, Criteria criteria);
    Mono<Long> countOwnedByCriteria(UUID ownerId, Criteria criteria);
    Mono<T> updateOwned(UUID id, UUID ownerId, Map<String, Object> fields);
}

// core/base/GenericRepository.java (entities with no owner): no findById, no findAll, no deleteById
@NoRepositoryBean
public interface GenericRepository<T extends BaseEntity>
        extends Repository<T, UUID>, GenericRepositoryCustom<T> {

    <S extends T> Mono<S> save(S entity);
}

// core/base/GenericRepositoryCustom.java
public interface GenericRepositoryCustom<T> {
    Mono<T> findLiveById(UUID id);
    Flux<T> selectByCriteria(Criteria criteria, Pageable pageable);
    Flux<T> selectByCriteria(Criteria criteria);
    Mono<Long> countByCriteria(Criteria criteria);
    Mono<T> update(UUID id, Map<String, Object> fields);
}
```

`GenericRepository` extends the Spring Data marker `Repository`, not `R2dbcRepository`, so
the unsafe inherited reads are not callable at all. In a repo whose `GenericRepository` still
extends `R2dbcRepository`, `findById`/`findAll` are still banned by convention.
Deleting is soft: `updateOwned(id, ownerId, Map.of("deletedAt", Instant.now(clock)))` (or `update(id, …)`
for an entity with no owner); both stamp `updated_at` and `updated_by` themselves.

An owned entity on `GenericRepository` would bring back `findLiveById(id)` and `update(id, …)`;
`ArchitectureTest.owned_entities_use_owned_repositories` fails the build when a repository extends
`GenericRepository` for an `OwnedEntity` (violation fixture `owned_entities_use_owned_repositories`).
The owner is the slice's owning id (`patientId`); the fragment names that property and a wrong
name fails at startup.

### Ids

New tables use a Postgres `uuid` primary key holding a **UUIDv7** (decided: D10):
`core/util/Ids.newId()`. Version 7 is time-ordered, so inserts append to the end of the index
and ids sort by creation; the database checks the format; it takes 16 bytes. The domain's
`create(…)` assigns it, so an object has its id from birth. Existing tables keep the id type
they have. An id is not a secret (it reveals its creation time); a `bigint` sequence is not
used: `/patients/1001`, `/patients/1002` invites the record-level attack of §6.

### Entity

`adapter/out/persistence/entity/{{Feature}}Entity.java`:

- `@Table(schema = "health_record", name = "vital_sign")`: snake_case, singular, schema
  always named.
- `implements BaseEntity` (which is `Persistable<UUID>`); `isNew()` is `createdAt == null`,
  with **no side effect**: auditing asks it before the insert, so an `isNew()` that minted the
  id would turn the insert into an update.
- `@Column("snake_case")` on every field.
- Audit columns filled by Spring Data auditing (decided: D11): `@CreatedBy` `created_by`,
  `@CreatedDate` `created_at`, `@LastModifiedBy` `updated_by`, `@LastModifiedDate`
  `updated_at`; and `deleted_at` (NULL = live). `core/config/AuditingConfig` takes the caller
  from the security context (`system` when there is none) and the time from the `Clock`.
- `@Data @NoArgsConstructor @AllArgsConstructor`; no logic beyond `isNew()`.

```java
@Table(schema = "health_record", name = "vital_sign")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class VitalSignEntity implements BaseEntity {

    @Id
    private UUID id;

    @Column("patient_id")
    private UUID patientId;

    // … one field per column …

    @CreatedBy        @Column("created_by")  private String createdBy;
    @CreatedDate      @Column("created_at")  private Instant createdAt;
    @LastModifiedBy   @Column("updated_by")  private String updatedBy;
    @LastModifiedDate @Column("updated_at")  private Instant updatedAt;
    @Column("deleted_at")                     private Instant deletedAt;

    @Override
    public boolean isNew() {
        return createdAt == null;
    }
}
```

Auditing covers `save` through a repository. `updateOwned(…)` and `update(id, fields)` go around
Spring Data's auditing, so they stamp the `@LastModifiedDate` and `@LastModifiedBy` columns themselves
from the same `Clock` and caller, and refuses an audit column as a field. A hand-written SQL
insert that skips the columns fails, because they are NOT NULL with no default; a hand-written
SQL update must set `updated_at` and `updated_by` itself. (decided: D11)

### Repository

`{{Feature}}R2dbcRepository extends OwnedRepository<{{Feature}}Entity>` plus the queries
criteria cannot express. Every hand-written query filters `deleted_at IS NULL`, names the
schema, and takes the owner when it serves a caller. No logging in a repository interface.

Spring Data's `findById`, `findAll` and `deleteById` skip the soft-delete filter, so
`GenericRepository` does not expose them and `ArchitectureTest.no_unfiltered_repository_reads`
fails the build on a call to them outside `core.base` (a repository that still extends
`R2dbcRepository` is caught too). Use `findLiveById` and `selectByCriteria`. (accepted: P14)

```java
public interface VitalSignR2dbcRepository extends OwnedRepository<VitalSignEntity> {

    @Query("""
            SELECT * FROM health_record.vital_sign
            WHERE patient_id = :patientId
              AND type = :type
              AND deleted_at IS NULL
            ORDER BY measured_at DESC
            """)
    Flux<VitalSignEntity> findLiveByPatientIdAndType(@Param("patientId") UUID patientId,
                                                     @Param("type") String type);
}
```

The fragment must be named exactly `<RepositoryInterfaceName>Impl`; a missing or misspelt
one fails context startup:

```java
@Repository
public class VitalSignR2dbcRepositoryImpl extends OwnedRepositoryCustomImpl<VitalSignEntity> {

    public VitalSignR2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                        ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, VitalSignEntity.class, "patientId", dateTimeProvider, auditor);
    }
}
```

A filtered, paged read from request parameters:

```java
Criteria criteria = DynamicCriteriaBuilder.buildSingleValueCriteria(entityTemplate, VitalSignEntity.class, filters,
        Set.of("type", "measuredAt"));               // this endpoint's filters; never the owner
return repository.selectOwnedByCriteria(patient.id(), criteria,
        PageRequest.of(page, size, Sort.by("measuredAt").descending()));
```

### Port and adapter

- The port (`application/port/out/{{Feature}}PersistencePort`) has only the operations
  the slice needs, named for what they do (`create`, `findLiveByPatientIdAndType`), in
  domain types.
- Every read that serves a caller takes the owner and puts it in the query
  (`findLiveByIdAndOwner(id, patientId)`): another owner's id reads as empty, and the
  service answers `*_NOT_FOUND`, never 403, so a record's existence is not revealed.
- The adapter implements it, maps through its `*EntityMapper` (MapStruct writes domain →
  entity; entity → domain is a `default` method calling the domain's `restore(…)`), and turns
  every database error into
  `AppException(ErrorCode.DATABASE_ERROR, detail, cause)`, logging ERROR with the exception
  once, here.
- Logs: DEBUG for reads and writes with ids; ERROR with the exception where it fails; never
  the object.

```java
@Override
public Mono<VitalSign> create(VitalSign vitalSign) {
    return repository.save(toEntity(vitalSign))
            .map(this::toDomain)
            .doOnSuccess(saved -> log.debug("Vital sign persisted: id={}", saved.getId()))
            .doOnError(e -> log.error("Vital sign insert failed: patientId={}", vitalSign.getPatientId(), e))
            .onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to save vital sign", e));
}
```

### Mapping (MapStruct)

MapStruct generates the mapping code at compile time (decided: D9). The kit passes
`-Amapstruct.unmappedTargetPolicy=ERROR` and `-Amapstruct.defaultComponentModel=spring`: a
target field nobody maps is a compile error, and each mapper is a bean.

```java
@Mapper
public interface VitalSignEntityMapper {

    VitalSignEntity toEntity(VitalSign vitalSign);

    default VitalSign toDomain(VitalSignEntity entity) {
        return VitalSign.restore(entity.getId(), entity.getPatientId(),
                VitalSignType.valueOf(entity.getType()), entity.getValue(), …);
    }
}

@Mapper
public interface VitalSignResponseMapper {

    @Mapping(target = "unit", expression = "java(vitalSign.getType().unit())")
    VitalSignResponseDto toDto(VitalSign vitalSign);
}
```

- Into the domain: only `create(…)` (new, rule applied) or `restore(…)` (stored). MapStruct
  never fills a domain object.
- `lombok-mapstruct-binding` lets MapStruct see Lombok's getters on entities.
- A mapper test round-trips every field and asserts each one; `equals` would hide a field both
  directions dropped. Kit sample: `build-sample.sh --violation mapstruct_unmapped_target` adds an
  entity column and the build fails with `Unmapped target property`.

### Transactions

`@Transactional` on the application service method whose steps must commit together
(decided: D8). On a method returning `Mono`/`Flux`, Spring runs it as a reactive transaction
through the `R2dbcTransactionManager` Boot configures:

```java
@Override
@Transactional
public Mono<VitalSignResponseDto> recordOwn(Caller caller, RecordVitalSignRequestDto request) {
    return resolvePatient(caller)
            .flatMap(patient -> persistencePort.create(VitalSign.create(patient.id(), …)))
            .flatMap(saved -> auditPort.record(saved.getId()).thenReturn(saved))
            .map(responseMapper::toDto);
}
```

- On the service, never on a controller or an adapter: the use case decides what is one unit.
- `TransactionalOperator` (`.as(transactionalOperator::transactional)`) only where the boundary
  is part of a larger chain and cannot be a method.
- An outside side effect (an HTTP call, a message) is not undone by a rollback: use
  `Mono.usingWhen` compensation (§8).

### Constraint violations

A write the database refuses by a constraint is a conflict, not a fault (accepted: P17): the
adapter maps `DataIntegrityViolationException` to `AppException(ErrorCode.CONFLICT)` (409) and
logs WARN with the constraint's name and ids only:

```java
.onErrorMap(DataIntegrityViolationException.class, e -> refused(vitalSign, e))

private AppException refused(VitalSign vitalSign, DataIntegrityViolationException e) {
    log.warn("Vital sign insert refused: constraint={}, id={}, patientId={}",
            ErrorCodes.constraintName(e), vitalSign.getId(), vitalSign.getPatientId());
    return new AppException(ErrorCode.CONFLICT);
}
```

The driver's exception is dropped, not wrapped: PostgreSQL's message carries the row's values
(`Key (mobile)=(01700000001)`). `ErrorCodes.constraintName` reads only the name.

### N+1

Never call a repository inside `flatMap` over a list of rows. Collect the ids and read once
with `selectByCriteria(Criteria.where("patientId").in(ids))`, then join in memory.

### Outbound HTTP adapters

`adapter/out/api/{{Remote}}ClientAdapter` implements a `*ClientPort`. `client/` holds the
`WebClient` calls, `dto/` the wire shapes with `toDomain()`. Every outbound call has a
timeout and a circuit breaker; a failure is logged ERROR with the exception here and mapped
to `AppException(DOWNSTREAM_UNAVAILABLE, detail, cause)`.

```java
return client.readings(patientId, since)
        .timeout(TIMEOUT)
        .transformDeferred(CircuitBreakerOperator.of(deviceHubCircuitBreaker))
        .map(DeviceReadingDto::toDomain)
        .doOnComplete(() -> log.debug("Device readings fetched: patientId={}", patientId))
        .doOnError(e -> log.error("Device hub call failed: patientId={}", patientId, e))
        .onErrorMap(e -> new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Device hub unavailable", e));
```

Templates: `templates/main/adapter/out/persistence/…`, `templates/main/adapter/out/api/{{Remote}}ClientAdapter.java`.
Kit: `kit/src/main/java/{{rootPath}}/core/base/`.

### Rules

- **Convention** Every repository is `OwnedRepository<E>` (rows that belong to someone) or `GenericRepository<E>` (no owner), plus a fragment named exactly `{Name}Impl` extending `OwnedRepositoryCustomImpl<E>` or `BaseRepositoryCustomImpl<E>`.
- **Enforced** An `OwnedEntity`'s repository is never a `GenericRepository`, so no owned row is read or updated by id alone (`ArchitectureTest.owned_entities_use_owned_repositories`). (accepted: P21)
- **Enforced (kit)** `updateOwned` refuses the owner column as a key: a row cannot be moved to another owner (the template's `…PersistenceIntegrationTest`). (accepted: P21)
- **Enforced (kit)** `DynamicCriteriaBuilder` takes each endpoint's allow-list of filter keys and refuses any other (`DynamicCriteriaBuilderTest`); the owner is never on it. (accepted: P21)
- **Enforced (kit)** The kit's `GenericRepository` exposes no `findById`/`findAll`; reads go through `findLiveById`, `selectByCriteria`, `countByCriteria` or a hand-written query.
- **Enforced** No call to `findById`, `findAll` or `deleteById` on a Spring Data repository outside `core.base` (`ArchitectureTest.no_unfiltered_repository_reads`). (accepted: P14)
- **Convention** Every hand-written query filters `deleted_at IS NULL` and names the schema.
- **Convention** Updates go by id (and owner) through `updateOwned(id, ownerId, fields)` or `update(id, fields)`, which resolve keys through the entity mapping and skip deleted rows; there is no `updateByFilter`. (accepted: P10, P21)
- **Convention** Never `BaseService`, `BaseUseCase` or `BaseController` in a new slice; no base adapter in the kit.
- **Enforced** Entities live in `adapter.out.persistence.entity` (ArchitectureTest).
- **Convention** Each entity is a `BaseEntity` (`Persistable<UUID>`) whose `isNew()` is `createdAt == null` with no side effect, with `@Table(schema, name)`, audit columns and `deleted_at`.
- **Convention** New ids are UUIDv7 from `Ids.newId()`, assigned by the domain's `create(…)`, stored as `uuid`. (decided: D10)
- **Convention** Audit columns are filled by Spring Data auditing from the caller and the `Clock` (`AuditingConfig`, kit), and `updateOwned`/`update` stamp them too; the template's `…AuditingIntegrationTest` checks the stored values, that a row without them is refused and that an update stamps them. (decided: D11)
- **Convention** Ports are narrow and slice-specific, in domain types; every read that serves a caller takes the owner in the query.
- **Enforced (kit)** Mapping is MapStruct with `-Amapstruct.unmappedTargetPolicy=ERROR`: an entity or DTO field nobody maps fails the compile (violation fixture `mapstruct_unmapped_target`). (decided: D9)
- **Enforced** Into the domain only through `create(…)` or `restore(…)`; `restore(…)` only in the persistence adapter (`domain_restore_only_from_persistence`). (decided: D5, D9, accepted: P22)
- **Convention** Adapters map a constraint violation to `AppException(CONFLICT)` and log WARN with the constraint's name and ids, dropping the driver's exception (accepted: P17); every other database error becomes `AppException(DATABASE_ERROR, detail, cause)`, logged once at ERROR with the exception.
- **Convention** Adapters log ids at DEBUG, never whole objects. (accepted: P11)
- **Convention** `@Transactional` on the application service method that is one unit of work; `TransactionalOperator` only inside a larger chain. (decided: D8)
- **Convention** No repository call inside a per-row `flatMap`; batch by ids.
- **Convention** Every outbound HTTP call has a timeout and a Resilience4j circuit breaker, and maps failures to `DOWNSTREAM_UNAVAILABLE`. (accepted: P6)
- **Convention** `SafeRepository<E>` is the target base layer; until it exists, the kit's `core/base/` is used.

## 10. Liquibase

Liquibase is the default. A repo that already uses Flyway keeps Flyway (§0).

### Where things go

```
src/main/resources/db/changelog/
├── db.changelog-master.yaml          the ordered list; new work appends one include
├── create-doctor-chamber-table.sql
└── create-vital-sign-table.sql       one new file per change
```

```yaml
databaseChangeLog:
  # existing includes stay exactly as they are
  - include:
      file: db/changelog/create-doctor-chamber-table.sql
  - include:
      file: db/changelog/create-vital-sign-table.sql
```

- One new SQL file per change, named `<verb>-<thing>[-table].sql`
  (`create-vital-sign-table.sql`, `add-unit-to-vital-sign.sql`), appended to
  `db.changelog-master.yaml` as an `include`.
- **Never edit an applied file.** The checksum covers the whole file; an edit fails startup
  everywhere it was applied. A fix is a new file.
- The app runs the migrations over JDBC at startup (`spring.liquibase.*`); it uses R2DBC
  otherwise. Liquibase's lock table keeps two replicas from migrating at once. When a service
  runs as several replicas on Kubernetes, migrations move to a job before the deploy and the
  app's database user loses DDL rights. (decided: D12)

### The model changeset

Formatted SQL (accepted: P13): every file starts with `--liquibase formatted sql`, has one
`--changeset elioo:<yyyy-mm-dd>-<slug>` and ends with the `--rollback` that undoes it.

- `CREATE TABLE <schema>.<table>`, snake_case, singular. **No `IF NOT EXISTS`** (decided: D12):
  a table that already exists in another shape must fail the changeset, not be recorded as
  applied with the drift hidden. Adopting an existing database is a precondition in one
  changeset, not a habit. The one exception is `CREATE SCHEMA IF NOT EXISTS`: a schema has no
  shape to drift, and whoever provisions the database may create it first.
- `id uuid` primary key: a UUIDv7 the application assigns (§9, decided: D10).
- Foreign keys named `<table>_<column>_fkey`, `uuid` too.
- Audit columns NOT NULL with **no default**: auditing fills them (decided: D11).
- `deleted_at` (NULL = live) and a partial index on live rows: `WHERE deleted_at IS NULL`.
- A `CHECK` constraint for every rule the domain enforces: a rule enforced in code is
  enforced in the database too.
- `COMMENT ON` the table and every column; PHI columns say `PHI.`

```sql
--liquibase formatted sql

--changeset elioo:2026-11-18-create-vital-sign-table
--comment: Vital sign table. One row per reading a patient records. Child of health_record.patient (1:N).
CREATE TABLE health_record.vital_sign (
    id               uuid                   NOT NULL,
    patient_id       uuid                   NOT NULL,
    type             character varying(32)  NOT NULL,
    value            numeric(8, 2)          NOT NULL,
    secondary_value  numeric(8, 2),
    unit             character varying(16)  NOT NULL,
    measured_at      timestamp with time zone NOT NULL,
    created_by       character varying(128) NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    updated_by       character varying(128) NOT NULL,
    updated_at       timestamp with time zone NOT NULL,
    deleted_at       timestamp with time zone,
    CONSTRAINT vital_sign_pkey PRIMARY KEY (id),
    CONSTRAINT vital_sign_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES health_record.patient (id),
    CONSTRAINT vital_sign_shape_chk CHECK (
        (type = 'BLOOD_PRESSURE') = (secondary_value IS NOT NULL)
    )
);

CREATE INDEX idx_vital_sign_patient_type_measured
    ON health_record.vital_sign (patient_id, type, measured_at DESC)
    WHERE deleted_at IS NULL;

COMMENT ON TABLE  health_record.vital_sign                 IS 'Vital-sign readings recorded by a patient.';
COMMENT ON COLUMN health_record.vital_sign.id              IS 'Primary key - UUIDv7 assigned by the application.';
COMMENT ON COLUMN health_record.vital_sign.value           IS 'Primary value; systolic for BLOOD_PRESSURE. PHI.';
-- … one COMMENT ON per column …

--rollback DROP TABLE health_record.vital_sign;
```

### The migration test

`LiquibaseMigrationTest` (in `src/integrationTest`) runs the real changelog against an empty
Postgres container, in three ways: it applies cleanly and creates the schema; a second run is a
no-op; and a full rollback (every changeset's `--rollback`, newest first) leaves no schema, after
which the changelog applies again. Kit:
`kit/src/integrationTest/java/{{rootPath}}/integration/LiquibaseMigrationTest.java`.

Templates: `templates/resources/db/changelog/create-{{table-kebab}}-table.sql`,
`templates/resources/db/changelog/master-include.yaml`.

### Rules

- **Convention** Changesets live in `src/main/resources/db/changelog/`, one new SQL file per change, appended to `db.changelog-master.yaml` as an `include`.
- **Convention** Never edit an applied changeset file; a fix is a new file.
- **Enforced (kit)** `LiquibaseMigrationTest` applies every changeset to an empty Postgres, again as a no-op, and rolls every one back.
- **Enforced** Every changeset file is formatted SQL with a `--changeset` id and a `--rollback` (`check-skill.sh templates` for the skill's own files; the rollback test for a service). (accepted: P13)
- **Convention** No `IF NOT EXISTS` on tables or indexes; only `CREATE SCHEMA IF NOT EXISTS`. (decided: D12)
- **Convention** Migrations run at startup until a service runs several replicas on Kubernetes; then a job runs them before the deploy. (decided: D12)
- **Convention** Tables are snake_case singular with a named schema, a `uuid` primary key (UUIDv7), named foreign keys, NOT NULL audit columns with no default, and `deleted_at`. (decided: D10, D11)
- **Convention** Indexes for live-row queries are partial: `WHERE deleted_at IS NULL`.
- **Convention** Every rule the domain enforces has a `CHECK` (or other constraint) in the database.
- **Convention** `COMMENT ON` the table and every column; PHI columns are marked.
- **Convention** A Flyway repo keeps Flyway; no Liquibase files are added to it.

## 11. Tests

Mocks for logic, real Postgres for anything with a constraint. Tests are written first
(§13).

### Kinds of test

| Kind | Where | Tools | Runs in |
|---|---|---|---|
| Unit: service | `src/test/java/<root>/<slice>/application/service/*ServiceTest` | `MockitoExtension`, `@Mock` ports, `@InjectMocks`, StepVerifier, AssertJ, `ArgumentCaptor` | `./gradlew test` (no Docker) |
| Unit: controller | `src/test/java/<root>/<slice>/adapter/in/controller/*ControllerTest` | Mocked use case; asserts status and envelope | `test` |
| Architecture | `src/test/java/<root>/ArchitectureTest` | ArchUnit: layers, suffix → package | `test` |
| Integration | `src/integrationTest/java/<root>/integration/<slice>/*ApiIntegrationTest` | `AbstractIntegrationTest`: one Postgres container for the whole run, `WebTestClient`, `DatabaseClient` | `integrationTest`, part of `check` (needs Docker) |
| Schema | `src/integrationTest/java/<root>/integration/LiquibaseMigrationTest` | Applies the changelog to an empty Postgres, asserts the schema, applies it again as a no-op | `integrationTest` |
| Outbound HTTP | integration tests | WireMock on a dynamic port; base URL injected with `@DynamicPropertySource`; stubs in `*WireMockStubs` | `integrationTest` |
| Paid or real cloud APIs | anywhere | `@EnabledIfEnvironmentVariable(named = "RUN_EXTERNAL_TESTS", matches = "true")` | by hand only |

### Shape of every test class

- `@DisplayName("VitalSignService")` on the class; one `@Nested` class per method under
  test, `@DisplayName("recordOwn()")`; `@DisplayName` in plain words on every test.
- Constants at the top (`IDENTITY`, `PATIENT_ID`, `MEASURED_AT`) and small `stub…()` and
  builder helpers.
- Every `Mono`/`Flux` is asserted with `StepVerifier`; values with AssertJ.
- Unhappy paths assert the `ErrorCode` and `verify(port, never())` on what must not happen.
- `ArgumentCaptor` checks what the service passed to a port.
- `// Given`, `// When & Then` comments mark the parts when a test has more than a few lines.
- Never mutate a mock's argument inside `thenAnswer`; build a new object.

```java
@ExtendWith(MockitoExtension.class)
@DisplayName("VitalSignService")
class VitalSignServiceTest {

    private static final Caller CALLER = new Caller("user-a", Set.of());
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");

    @Mock private PatientUseCase patientUseCase;
    @Mock private VitalSignPersistencePort vitalSignPersistencePort;
    @Spy private VitalSignResponseMapper responseMapper = Mappers.getMapper(VitalSignResponseMapper.class);
    @InjectMocks private VitalSignService service;

    private void stubPatientResolves() {
        when(patientUseCase.findByIdentity(CALLER.userId()))
                .thenReturn(Mono.just(new PatientRefDto(PATIENT_ID)));   // the owner slice's DTO, never its domain
    }

    @Nested
    @DisplayName("recordOwn()")
    class RecordOwn {

        // Both directions of the shape rule, written before the code:
        @Test
        @DisplayName("rejects blood pressure without a diastolic value")
        void rejectsBloodPressureWithOneValue() {
            stubPatientResolves();

            StepVerifier.create(service.recordOwn(CALLER, request(VitalType.BLOOD_PRESSURE, "120", null)))
                    .expectErrorSatisfies(e -> assertThat(((AppException) e).getErrorCode())
                            .isEqualTo(ErrorCode.VITAL_VALUE_SHAPE_INVALID))
                    .verify();

            verify(vitalSignPersistencePort, never()).create(any());
        }

        @Test
        @DisplayName("persists blood pressure with both values, the patient FK and its unit")
        void persistsBloodPressure() { … }

        @Test
        @DisplayName("rejects a pulse that carries a second value")
        void rejectsPulseWithTwoValues() { … }

        @Test
        @DisplayName("errors PATIENT_NOT_FOUND and never touches the port when the patient is unknown")
        void unknownPatient() { … }
    }
}
```

Templates: `templates/test/application/service/{{Feature}}ServiceTest.java`,
`templates/test/adapter/in/controller/{{Feature}}ControllerTest.java`.

### Integration tests

`AbstractIntegrationTest` (kit) is the base of every integration test:

- `@SpringBootTest(webEnvironment = RANDOM_PORT)`, `@AutoConfigureWebTestClient`,
  `@ActiveProfiles({"test", "integration"})`, `@Import` of test configs that replace outside
  services (identity provider, notification sender).
- One `PostgreSQLContainer` started once in a static block and shared by every subclass
  (singleton), wired in with `@DynamicPropertySource` for both R2DBC and Liquibase.
- `@BeforeEach` cleanup reads the base tables of the schema from `information_schema`,
  asserts the list is not empty, and truncates them all with `CASCADE`. A table added by a
  later changeset is cleaned without anyone remembering it, and an empty list fails instead
  of passing vacuously.

```java
@BeforeEach
void cleanDatabase() {
    List<String> tables = databaseClient.sql("""
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'health_record' AND table_type = 'BASE TABLE'
              AND table_name NOT LIKE 'databasechangelog%'
            """)
            .map(row -> row.get("table_name", String.class))
            .all().collectList().block();
    assertThat(tables).as("tables to clean").isNotEmpty();
    databaseClient.sql("TRUNCATE " + String.join(", ",
            tables.stream().map(t -> "health_record." + t).toList()) + " CASCADE").then().block();
}
```

An integration test checks the status, the envelope, the row in the table, and every
database constraint on its own (insert past the service and assert the constraint's name in
the error):

```java
@Test
@DisplayName("the CHECK constraint refuses a pulse with a second value, even past the service")
void databaseRefusesWrongShape() {
    String patientId = givenPatient("PT123456789");

    StepVerifier.create(databaseClient.sql("""
                    INSERT INTO health_record.vital_sign (id, patient_id, type, value, secondary_value, unit, measured_at)
                    VALUES ('x', :p, 'PULSE', 72, 1, 'bpm', now())
                    """)
                    .bind("p", patientId)
                    .then())
            .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("vital_sign_shape_chk"))
            .verify();
}
```

Template: `templates/integrationTest/{{Feature}}ApiIntegrationTest.java`.
Kit: `kit/src/integrationTest/java/{{rootPath}}/integration/`.

### Guards that must fail for the right reason

- **A regression test is replayed against the old code** before it counts. It must fail
  there, and its failure message must name the bug (`expected: VITAL_VALUE_SHAPE_INVALID
  but was: …`), not a `NullPointerException` in the test's own setup.
- **For a rule with two directions** (accept X, still reject Y), write both tests before the
  implementation. A one-directional fix passes the safe case and hides the dangerous one.
- **A path with a database constraint is tested on real Postgres**, never only with a mock:
  a mock cannot fail the way the database fails.
- **A check derived from the system** (tables from `information_schema`) guards itself
  against an empty result.
- **Match the field, not the document**: assert on `$.error.code`, not on a substring of the
  whole body.

### Rules

- **Convention** Unit tests use `MockitoExtension`, `@Mock` ports and `@InjectMocks`; no Spring context.
- **Convention** One `@Nested` class per method under test; `@DisplayName` on the class, every nested class and every test.
- **Convention** Every `Mono`/`Flux` is asserted with `StepVerifier`; values with AssertJ.
- **Convention** Rejections assert the `ErrorCode` and `verify(…, never())` on the port.
- **Convention** Every rule is tested in both directions (accepts what it should, rejects what it should), and both tests are written before the code.
- **Enforced** `ArchitectureTest` runs in every build.
- **Convention** Integration tests extend `AbstractIntegrationTest`: one singleton Postgres container, `WebTestClient`, `DatabaseClient`, `@DynamicPropertySource`. (accepted: P3)
- **Convention** Cleanup truncates the tables found in `information_schema` and fails if it finds none. (accepted: P7)
- **Convention** Every database constraint is exercised against real Postgres in an integration test.
- **Convention** Outbound HTTP is stubbed with WireMock, including timeout and open-circuit paths. (accepted: P6)
- **Convention** Tests that call paid or real cloud APIs are gated with `@EnabledIfEnvironmentVariable`.
- **Convention** A regression test is replayed against the old code and its failure names the bug.

## 12. Build and ship

`./gradlew build` runs every gate. CI runs the same command.

### Gates

| Gate | What it checks | Config |
|---|---|---|
| Tests | Unit tests (`test`) and Testcontainers tests (`integrationTest`, needs Docker) | `tasks.named('test')`, `testing.suites` (§2) |
| Spotless | Import order (`java`, `javax`, `jakarta`, `org`, `com`, others), unused imports, trailing whitespace, final newline, 4-space indent | `spotless { java { … } }` (kit `gradle/spotless.gradle`) |
| Checkstyle | No `.block()` in main code, no `System.out`/`System.err`, no inline fully-qualified project type, lowercase packages, file ≤ 900 lines, method ≤ 120, parameters ≤ 13 (limits only go down); off for test sources | `config/checkstyle/checkstyle.xml` |
| ArchUnit | Layers and which suffix lives in which package | `ArchitectureTest` |
| JaCoCo | Floor of 70% line / 50% branch, raised over time | `jacocoTestCoverageVerification` |
| SonarQube | Quality gate; CI waits for it | `sonar.qualitygate.wait=true` |

`./gradlew spotlessApply` fixes formatting. If ArchUnit or Checkstyle refuses, the code
moves, not the rule.

### Dockerfile

Fixed shape (decided: D14):

- Two stages. The builder runs the project's own Gradle wrapper on `eclipse-temurin:21-jdk`, so
  the Gradle version lives in one place (`gradle-wrapper.properties`) and no image tag can
  disagree with it.
- Build files are copied and dependencies resolved **before** the source: a source change does
  not download the world again.
- Spring Boot's own layers (`java -Djarmode=tools -jar app.jar extract --layers`):
  dependencies, loader, snapshot dependencies, application, in that order.
- A non-root user, `USER 10001`, who owns `/var/log/elioo` so a mounted volume is writable.
- `-XX:MaxRAMPercentage=75`: the heap follows the container's memory limit.
- No secrets or env files in the image; no `HEALTHCHECK` (the JRE image has no curl): the
  orchestrator probes `/actuator/health` over HTTP.

```dockerfile
# syntax=docker/dockerfile:1
# GUIDE §12 (decided: D14). Two stages: Gradle builds the jar; a layered copy runs on the JRE as
# a non-root user. Build context: the repository root.
# Single-module repo: drop "services/health-record/" from the paths and ":services:health-record" from the tasks.

# --- build ---------------------------------------------------------------------------------
# The project's own wrapper picks the Gradle version (gradle/wrapper/gradle-wrapper.properties),
# so the image and the build never disagree about it.
FROM eclipse-temurin:21-jdk AS builder
WORKDIR /workspace

# Build files first: dependency resolution is cached until one of them changes.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY config ./config
COPY services/health-record/build.gradle services/health-record/build.gradle
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :services:health-record:dependencies --no-daemon -q > /dev/null

COPY services/health-record/src services/health-record/src
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :services:health-record:bootJar -x test --no-daemon -q

# Spring Boot's own layering: dependencies change rarely, the application often.
RUN java -Djarmode=tools -jar services/health-record/build/libs/health-record.jar extract --layers --destination extracted

# --- run -----------------------------------------------------------------------------------
FROM eclipse-temurin:21-jre
WORKDIR /app

# A non-root user. The log directory belongs to it, so a volume mounted there is writable.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --no-create-home app \
    && mkdir -p /var/log/elioo \
    && chown 10001:10001 /var/log/elioo

COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

USER 10001
EXPOSE 8080

# No secrets or env files baked in: configuration comes from the environment.
# No HEALTHCHECK: the JRE image has no curl; the orchestrator probes /actuator/health over HTTP.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "health-record.jar"]
```

### docker-compose.yml (local)

`docker compose up -d` starts Postgres and the mock OAuth2 issuer (§6) and the service runs from
the IDE; `--profile app` also runs the service's image, with its logs on a named volume so they
survive a restart (decided: D13).

```yaml
# GUIDE §6, §12. Local only.
#   docker compose up -d                 Postgres and the mock OAuth2 issuer; run the app from the IDE
#   docker compose --profile app up -d   the same, plus the service's image
# A token for any caller (the subject is the client_id):
#   curl -s -X POST localhost:8090/default/token -d grant_type=client_credentials -d client_id=user-a -d client_secret=any
# The mock names itself after the host the token request used, so a token for the app running
# in compose is fetched with -H "Host: mock-auth:8080".
services:
  postgres:
    image: postgres:17-alpine
    environment:
      POSTGRES_DB: health_record
      POSTGRES_USER: elioo
      POSTGRES_PASSWORD: elioo            # local only
    ports:
      - "${POSTGRES_PORT:-5433}:5432"
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U elioo -d health_record"]
      interval: 2s
      retries: 30

  mock-auth:
    image: ghcr.io/navikt/mock-oauth2-server:7.0.1
    ports:
      - "${AUTH_PORT:-8090}:8080"

  health-record:
    profiles: ["app"]
    build: .
    image: ${IMAGE:-health-record:local}
    depends_on:
      postgres:
        condition: service_healthy
      mock-auth:
        condition: service_started
    environment:
      SPRING_PROFILES_ACTIVE: local
      DB_R2DBC_URL: r2dbc:postgresql://postgres:5432/health_record
      DB_JDBC_URL: jdbc:postgresql://postgres:5432/health_record
      DB_USERNAME: elioo
      DB_PASSWORD: elioo
      SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUERURI: http://mock-auth:8080/default
      MANAGEMENT_TRACING_EXPORT_ZIPKIN_ENABLED: "false"
    ports:
      - "${APP_PORT:-8080}:8080"
    volumes:
      - health-record-logs:/var/log/elioo   # logs survive a restart (decided: D13)

volumes:
  health-record-logs:
```

Kit check: `scripts/build-sample.sh --up` builds the image, checks it runs as uid 10001, starts
this stack, fetches a token from the mock issuer, creates and lists a record through the API, and
finds the request lines, with the caller's `userId`, in the log file on the volume.

### GitHub Actions

`.github/workflows/ci-cd.yml`: on every push, `./gradlew clean check` (Docker is available,
so Testcontainers works); on `main`, the Sonar gate, then the image to GHCR tagged with the
commit SHA; one deploy at a time.

```yaml
concurrency:
  group: deploy-${{ github.ref }}
  cancel-in-progress: false        # one deploy at a time

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21' }
      - uses: gradle/actions/setup-gradle@v4
      - run: ./gradlew clean check
      - run: ./gradlew sonar -Dsonar.qualitygate.wait=true
        if: github.ref == 'refs/heads/main'
        env: { SONAR_TOKEN: '${{ secrets.SONAR_TOKEN }}' }
  image:
    needs: build
    if: github.ref == 'refs/heads/main'
    permissions: { contents: read, packages: write }
    # docker login ghcr.io, build, push ghcr.io/<repo>:<sha>
```

Kit: `kit/.github/workflows/ci-cd.yml`, `kit/Dockerfile`.

### Configuration

- `application.properties` holds shared defaults; every secret, URL and credential comes
  from an environment variable (`${DB_PASSWORD}`); nothing secret is committed.
- Profiles: `local`, `dev`, `staging`, `prod` (`application-<profile>.properties`), chosen
  by `SPRING_PROFILES_ACTIVE` and nothing else: **no default profile**. A production start that
  forgot the variable would otherwise load `application-local.properties`, whose mock issuer and
  audience satisfy the security startup check (§6). Local runs set `SPRING_PROFILES_ACTIVE=local`
  in the IDE run configuration; `docker-compose.yml` sets it for the app.
- R2DBC for the app and JDBC for Liquibase, both from the environment.
- Log levels per package from the environment (§7).

```properties
spring.application.name=health-record
spring.r2dbc.url=${DB_R2DBC_URL}
spring.r2dbc.username=${DB_USERNAME}
spring.r2dbc.password=${DB_PASSWORD}
spring.liquibase.url=${DB_JDBC_URL}
spring.liquibase.user=${DB_USERNAME}
spring.liquibase.password=${DB_PASSWORD}
spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.yaml
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Kit: `kit/src/main/resources/application.properties`.

### rest.http

Every endpoint gets one hand-run request in `rest.http` at the service root. Locally the token
comes from the mock issuer that `docker compose up` starts (§6):

```http
### Get a token for a local caller (mock-oauth2-server)
# @name token
POST http://localhost:8090/default/token
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials&client_id=user-a&client_secret=any

### Record a blood pressure reading
POST http://localhost:8080/api/v2/health-record/patient/vitals
Content-Type: application/json
Authorization: Bearer {{token.response.body.access_token}}
Trace-Id: local-{{$uuid}}

{ "type": "BLOOD_PRESSURE", "value": 120, "secondaryValue": 80, "measuredAt": "2026-11-18T08:30:00Z" }
```

### Rules

- **Enforced** Spotless: import order `java`, `javax`, `jakarta`, `org`, `com`, others; no unused imports; no trailing whitespace; final newline; 4-space indent.
- **Enforced** Checkstyle: no blocking call in main code (`.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()`), no `System.out`/`System.err`, no inline fully-qualified project type, lowercase packages, files ≤ 900 lines, methods ≤ 120 lines, ≤ 13 parameters; limits only go down. Only `build/generated/` is excluded.
- **Enforced** ArchUnit `ArchitectureTest` runs in every build.
- **Enforced** JaCoCo floor 70% line / 50% branch in `check`, raised over time.
- **Convention** The Sonar quality gate is waited on in CI (`sonar.qualitygate.wait=true`).
- **Convention** The Dockerfile is the fixed one above: wrapper build, cached dependency layer, Boot layers, `USER 10001`, `MaxRAMPercentage=75`, no secrets, no `HEALTHCHECK`. (decided: D14)
- **Convention** `docker-compose.yml` runs Postgres and mock-oauth2-server locally; the service's image under the `app` profile, logs on a named volume. (decided: D13, D4)
- **Convention** GitHub Actions runs `./gradlew clean check` on every push; on `main`, Sonar, then the image to GHCR tagged with the SHA; one deploy at a time.
- **Convention** Secrets and URLs come from environment variables; profiles are `local`, `dev`, `staging`, `prod`.
- **Convention** Every endpoint has a request in `rest.http`.

## 13. Adding a slice

TDD order. Each step names the template it starts from (`templates/`) and the section with
its rules.

1. Create the package tree (§4), leaving out folders the slice does not need.
2. Write the domain class first, framework-free and always valid (`create(…)` applies the rule,
   `restore(…)`, getters only), with its test at the rule's boundaries
   (`main/domain/{{Feature}}.java`, `{{Feature}}Type.java`, `test/domain/{{Feature}}Test.java`; §5).
3. Add `{{Feature}}UseCase` in `application/port/in`, with the request and response DTOs
   beside it (`…/port/in/…`; §4, §6).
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

### Rules

- **Convention** A slice is built in this order, tests before the code they test (TDD).
- **Convention** A step the repo does not need is skipped and said so; a step that cannot be done from the repo (route registration elsewhere) is reported, not dropped silently.
- **Enforced** Step 12, `./gradlew build`, runs every gate in §12.

## 14. Decisions

`decisions.md`, next to this file, records every proposed improvement and Tanvir's verdict:
P1–P7, P9–P14 and P16–P18 accepted; P8 rejected; P15 superseded by D18. Its "Team review
2026-11-21" table lists D1–D20, and "Fixed defects" lists what was fixed at once under D20.

- The guide holds only what Tanvir has accepted. A rule that came from a proposal says
  `(accepted: P<n>)`.
- Something better than the guide is **proposed, never applied**: a new entry in
  `decisions.md` with status `proposed`, evidence, change, cost and a lean, and a line in the
  reply.
- Code the task touches is brought in line with the guide; a violation outside the task is
  reported, not fixed; a review reports and fixes only when asked.
- A **rejected** proposal is never proposed again. Before proposing, read `decisions.md`.
- When a proposal is accepted, the section it names changes in the same commit and the entry
  records the date.
- A confirmed defect in what the skill provides (a kit file, a template, a guide sample that
  breaks the guide's own rule) is not a proposal: it is fixed at once with a test that fails on
  it first, and logged under "Fixed defects". (decided: D20)
