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
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    configurations {
        compileOnly {
            extendsFrom annotationProcessor
        }
    }

    // The catalog's Testcontainers version wins over the one the Boot BOM manages; bump it in the catalog only.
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
    // If a Checkstyle release pulls in the legacy google-collections beside guava, prefer guava.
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
        finalizedBy jacocoTestReport
    }
}
```

What each block is for:

- **Toolchain** `JavaLanguageVersion.of(25)`: every module compiles with Java 25 whatever
  JDK runs Gradle.
- **Boot BOM** through `dependencyManagement`: library versions Spring Boot manages are never
  written by hand.
- **Lombok in all four scopes** (`compileOnly`, `annotationProcessor`, `testCompileOnly`,
  `testAnnotationProcessor`): tests use builders too.
- **`-parameters`**: Spring binds `@PathVariable`/`@RequestParam` and constructor names by
  reflection; without it, binding by name breaks.
- **Checkstyle, JaCoCo, Spotless** applied to every module (§12). Checkstyle is off for
  `checkstyleTest` and `checkstyleIntegrationTest`: tests may `.block()` and have long fixtures.
- **`ext['testcontainers.version']`**: the Boot BOM manages a Testcontainers version too; this
  makes the catalog's win, so a bump happens in the catalog only.

Kit: `kit/common/gradle/build.gradle`, `kit/common/gradle/spotless.gradle`.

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
ff4j                        = "3.0.0"
openfeature                 = "1.23.0"
json-schema-validator       = "3.0.9"
awssdk                      = "2.60.0"

[libraries]
# Both stacks
mapstruct                   = { module = "org.mapstruct:mapstruct",                             version.ref = "mapstruct" }
mapstruct-processor         = { module = "org.mapstruct:mapstruct-processor",                   version.ref = "mapstruct" }
lombok-mapstruct-binding    = { module = "org.projectlombok:lombok-mapstruct-binding",          version.ref = "lombok-mapstruct-binding" }
resilience4j-circuitbreaker = { module = "io.github.resilience4j:resilience4j-circuitbreaker",  version.ref = "resilience4j" }
logstash-encoder            = { module = "net.logstash.logback:logstash-logback-encoder",      version.ref = "logstash" }
testcontainers-postgres     = { module = "org.testcontainers:testcontainers-postgresql",        version.ref = "testcontainers" }
testcontainers-junit        = { module = "org.testcontainers:testcontainers-junit-jupiter",     version.ref = "testcontainers" }
testcontainers-kafka       = { module = "org.testcontainers:testcontainers-kafka",             version.ref = "testcontainers" }
archunit                    = { module = "com.tngtech.archunit:archunit-junit5",                version.ref = "archunit" }
wiremock                    = { module = "org.wiremock:wiremock-standalone",                    version.ref = "wiremock" }
java-uuid-generator         = { module = "com.fasterxml.uuid:java-uuid-generator",             version.ref = "java-uuid-generator" }
ff4j-core                   = { module = "org.ff4j:ff4j-core",                                  version.ref = "ff4j" }
openfeature-sdk             = { module = "dev.openfeature:sdk",                                 version.ref = "openfeature" }
json-schema-validator       = { module = "com.networknt:json-schema-validator",                  version.ref = "json-schema-validator" }
awssdk-s3                   = { module = "software.amazon.awssdk:s3",                           version.ref = "awssdk" }
awssdk-url-connection-client = { module = "software.amazon.awssdk:url-connection-client",        version.ref = "awssdk" }

# Reactive stack
springdoc-webflux           = { module = "org.springdoc:springdoc-openapi-starter-webflux-ui",  version.ref = "springdoc" }
resilience4j-reactor        = { module = "io.github.resilience4j:resilience4j-reactor",         version.ref = "resilience4j" }
testcontainers-r2dbc        = { module = "org.testcontainers:testcontainers-r2dbc",             version.ref = "testcontainers" }

# Servlet stack
springdoc-webmvc            = { module = "org.springdoc:springdoc-openapi-starter-webmvc-ui",   version.ref = "springdoc" }

[plugins]
spring-boot                  = { id = "org.springframework.boot",        version.ref = "spring-boot" }
spring-dependency-management = { id = "io.spring.dependency-management", version.ref = "spring-dependency-management" }
spotless                     = { id = "com.diffplug.spotless",           version.ref = "spotless" }
sonarqube                    = { id = "org.sonarqube",                   version.ref = "sonarqube" }
```

An old repo with typed versions migrates to the catalog when its build is next touched.

Kit: `kit/common/gradle/libs.versions.toml`. One catalog serves both stacks; each stack takes only
its own entries (P4: one version per library).

### Reactive

#### Service build file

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
    implementation 'org.springframework.boot:spring-boot-starter-opentelemetry'   // Micrometer Tracing on the OpenTelemetry bridge; OTLP export of traces and metrics (P43)
    implementation 'com.github.ben-manes.caffeine:caffeine'   // in-process caches in outbound adapters (§9, P45)
    implementation libs.mapstruct
    annotationProcessor libs.mapstruct.processor
    annotationProcessor libs.lombok.mapstruct.binding   // Lombok's getters exist before MapStruct reads them
    testAnnotationProcessor libs.mapstruct.processor
    implementation libs.springdoc.webflux
    implementation libs.resilience4j.reactor
    implementation libs.resilience4j.circuitbreaker
    implementation libs.logstash.encoder
    implementation libs.java.uuid.generator   // UUIDv7 ids (§9)
    implementation libs.ff4j.core             // feature flags: local snapshot and rules (P41)
    implementation libs.openfeature.sdk       // feature flags: the evaluation API (P41)
    runtimeOnly 'org.postgresql:r2dbc-postgresql'
    runtimeOnly 'org.postgresql:postgresql'          // Liquibase runs over JDBC

    testImplementation 'io.projectreactor:reactor-test'
    testImplementation 'org.springframework.boot:spring-boot-starter-webflux-test'
    testImplementation 'org.springframework.boot:spring-boot-starter-security-test'   // mockJwt() in @WebFluxTest
    testImplementation 'org.mockito:mockito-junit-jupiter'
    testImplementation 'org.assertj:assertj-core'
    testImplementation libs.archunit
    testImplementation libs.wiremock   // the flag refresher's tests: ff4j's REST API as it answers (P41)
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

New services start on Spring Boot 4.1.3, Gradle 9.9.2 and Java 25 (decided: D15, P34); existing
services stay on the version they run until they are migrated on purpose. Boot 4 splits its
auto-configuration into modules, so each technology has its own starter:
`spring-boot-starter-liquibase` (Liquibase runs over its own JDBC connection beside R2DBC),
`spring-boot-starter-webclient` (outbound HTTP, §9), `spring-boot-starter-opentelemetry`
(Micrometer Tracing on the OpenTelemetry bridge, with OTLP export of traces and metrics; P43), and
`spring-boot-starter-webflux-test` for `@WebFluxTest` and `@AutoConfigureWebTestClient`. The
integration suite adds `spring-boot-starter-opentelemetry-test` for `@AutoConfigureTracing` and
`@AutoConfigureMetrics`.

JaCoCo excludes wiring, data shapes and the shared base layer, as the source repos do, and
counts **both** suites: persistence adapters are proved by the integration suite, so a
unit-only count reads them as 0% however well they are tested.

The Gradle version is pinned by the wrapper (`gradle/wrapper/gradle-wrapper.properties`,
`distributionUrl` …`gradle-9.9.2-bin.zip`); nobody builds with a locally installed Gradle.

In a single-module repo the root `build.gradle` holds both halves: the `subprojects {}`
content at top level plus the service's dependencies.

#### The integrationTest suite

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
                implementation 'org.springframework.boot:spring-boot-starter-opentelemetry-test'   // @AutoConfigureTracing, @AutoConfigureMetrics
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

Kit: `kit/reactive/gradle/service.build.gradle`, `kit/reactive/gradle/integration-test-suite.gradle`.

### Servlet

#### Service build file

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

    implementation 'org.springframework.boot:spring-boot-starter-webmvc'      // Spring MVC on Tomcat; requests on virtual threads
    implementation 'org.springframework.boot:spring-boot-starter-restclient'  // outbound HTTP adapters (§9)
    implementation 'io.projectreactor.netty:reactor-netty-http'               // the RestClient engine, never the JDK HttpClient (§9)
    implementation 'org.springframework.boot:spring-boot-starter-validation'
    implementation 'org.springframework.boot:spring-boot-starter-actuator'
    implementation 'org.springframework.boot:spring-boot-starter-security-oauth2-resource-server'   // JWT verified locally (§6)
    implementation 'org.springframework.boot:spring-boot-starter-data-jdbc'   // Spring Data JDBC, JdbcClient, HikariCP (§9)
    implementation 'org.springframework.boot:spring-boot-starter-liquibase'   // runs on the app's DataSource
    implementation 'org.springframework.boot:spring-boot-starter-opentelemetry'   // Micrometer Tracing on the OpenTelemetry bridge; OTLP export of traces and metrics (P43)
    implementation 'com.github.ben-manes.caffeine:caffeine'   // in-process caches in outbound adapters (§9, P45)
    implementation libs.mapstruct
    annotationProcessor libs.mapstruct.processor
    annotationProcessor libs.lombok.mapstruct.binding   // Lombok's getters exist before MapStruct reads them
    testAnnotationProcessor libs.mapstruct.processor
    implementation libs.springdoc.webmvc
    implementation libs.resilience4j.circuitbreaker
    implementation libs.logstash.encoder
    implementation libs.java.uuid.generator   // UUIDv7 ids (§9)
    implementation libs.ff4j.core             // feature flags: local snapshot and rules (P41)
    implementation libs.openfeature.sdk       // feature flags: the evaluation API (P41)
    runtimeOnly 'org.postgresql:postgresql'

    testImplementation 'org.springframework.boot:spring-boot-starter-webmvc-test'
    testImplementation 'org.springframework.boot:spring-boot-starter-security-test'   // jwt() in @WebMvcTest
    testImplementation 'org.mockito:mockito-junit-jupiter'
    testImplementation 'org.assertj:assertj-core'
    testImplementation libs.archunit
    testImplementation libs.wiremock   // the kit's HTTP-client pool and timeout tests (§9), the flag refresher's (P41)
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

The same file as the reactive one, with the servlet starters: `spring-boot-starter-webmvc`
(Spring MVC on Tomcat; `spring.threads.virtual.enabled=true` puts each request on its own virtual
thread), `spring-boot-starter-restclient` with `reactor-netty-http` as its engine (outbound HTTP,
§9; never the JDK `HttpClient`), `spring-boot-starter-data-jdbc` (Spring Data JDBC, `JdbcClient`
and HikariCP; no JPA), and `spring-boot-starter-liquibase`, which runs on the app's own
`DataSource`. `spring-boot-starter-webmvc-test` gives `@WebMvcTest` and `MockMvcTester`;
`reactor-test` and `resilience4j-reactor` are not needed. MapStruct, `checkstyleDomain` and JaCoCo
are unchanged.

#### The integrationTest suite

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
                implementation 'org.springframework.boot:spring-boot-starter-webmvc-test'   // RestTestClient, @AutoConfigureRestTestClient
                implementation 'org.springframework.boot:spring-boot-starter-security-test'
                implementation 'org.springframework.boot:spring-boot-starter-opentelemetry-test'   // @AutoConfigureTracing, @AutoConfigureMetrics
                implementation 'org.liquibase:liquibase-core'
                implementation 'org.postgresql:postgresql'
                implementation catalog.findLibrary('testcontainers-postgres').get()
                implementation catalog.findLibrary('testcontainers-junit').get()
                implementation catalog.findLibrary('wiremock').get()
                compileOnly 'org.projectlombok:lombok'
                annotationProcessor 'org.projectlombok:lombok'
            }
            targets {
                all {
                    testTask.configure {
                        shouldRunAfter(test)
                    }
                }
            }
        }
    }
}

// The suite compiles against the service itself (project()) and must also see the service's own
// dependencies (Spring MVC, Spring Data JDBC, validation), which `implementation project()` does not pass on.
// Declared after the suite: the suite creates these configurations (Gradle 9 refuses them earlier).
configurations {
    integrationTestImplementation.extendsFrom implementation
    integrationTestRuntimeOnly.extendsFrom runtimeOnly
}


tasks.named('check') {
    dependsOn testing.suites.integrationTest   // never removed from check
}
```

The reactive suite without `webflux-test`, `reactor-test` or `testcontainers-r2dbc`.
`spring-boot-starter-webmvc-test` brings `spring-boot-resttestclient`: integration tests call the
running service through `RestTestClient` (`@AutoConfigureRestTestClient`) and clean the database
with `JdbcClient`.

Kit: `kit/servlet/gradle/service.build.gradle`, `kit/servlet/gradle/integration-test-suite.gradle`.

### Rules

- **Convention** The root build applies `java`, dependency management, Checkstyle, JaCoCo and Spotless to every module and sets toolchain `JavaLanguageVersion.of(25)`.
- **Convention** Spring Boot's BOM manages library versions; Lombok is declared in `compileOnly`, `annotationProcessor`, `testCompileOnly` and `testAnnotationProcessor`.
- **Convention** Every `JavaCompile` task passes `-parameters`.
- **Convention** Every version the BOM does not manage is in `gradle/libs.versions.toml`; build files reference `libs.*`, never a typed version. (accepted: P4)
- **Convention** Integration tests are a `jvm-test-suite` named `integrationTest` under `src/integrationTest/java`, and `check` depends on it. (accepted: P3)
- **Enforced** JaCoCo verification (line 70%, branch 50%, unit and integration suites together) is part of `check` (§12).
- **Convention** New services use the versions in the kit's catalog: Spring Boot 4.1.3, Gradle 9.9.2 through the wrapper, Java 25. (decided: D15, P34)
