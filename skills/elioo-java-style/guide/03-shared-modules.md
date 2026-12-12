## 3. Shared modules

A shared module is a real Spring Boot starter, not a folder of classes a service scans.

### Rules for building one

- It has `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
  listing its auto-configuration class. It loads because it is on the classpath, never
  because a service scans its package.
- Every bean is `@ConditionalOnMissingBean`, so a service replaces one by declaring its own;
  the whole module switches off with `elioo.<module>.enabled=false`.
- Settings come from one `@ConfigurationProperties` class with the prefix `elioo.<module>`.
  A class carried over from the kit (`RequestLogProperties`) keeps its own prefix: it is the kit's, not the module's.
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
    api 'org.springframework.boot:spring-boot-starter-webflux'     // servlet stack: spring-boot-starter-webmvc
    api 'io.micrometer:micrometer-tracing-bridge-otel'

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
@EnableConfigurationProperties({WebStarterProperties.class, RequestLogProperties.class})
@ConditionalOnProperty(prefix = "elioo.web", name = "enabled", havingValue = "true", matchIfMissing = true)
public class WebStarterAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public IWebFilter iWebFilter(Clock clock, RequestLogProperties properties) {
        return new IWebFilter(clock, properties);   // servlet kit: new IWebFilter(clock, properties, tracer), an ObjectProvider<Tracer>
    }

    @Bean
    @ConditionalOnMissingBean
    public ContextPropagationConfig contextPropagationConfig() {   // reactive kit only; the servlet kit needs none
        return new ContextPropagationConfig();
    }

    @Bean
    @ConditionalOnMissingBean
    public GlobalExceptionHandler globalExceptionHandler(Clock clock, WebStarterProperties properties) {
        return new GlobalExceptionHandler(clock, properties.problemBaseUri());
    }
}
```

### How a service uses one

1. **Automatic.** Add the dependency and write nothing. Spring Boot reads
   `AutoConfiguration.imports` and registers the filter, the request-context propagation (reactive only:
   `ContextPropagationConfig`; the servlet stack needs none) and the exception handler. To replace one, declare your own bean of that type; to drop the starter, set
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

    /** Seconds a client waits before it retries, sent as {@code Retry-After}; 0, the default, sends none. */
    default int getRetryAfterSeconds() {
        return 0;
    }
}

// services/health-record: each service keeps its own enum
package com.elioo.healthrecord.core.validation;

@Getter
public enum HealthRecordErrorCode implements ErrorCode {

    PATIENT_NOT_FOUND(404, "Patient not found"),
    VITAL_SIGN_NOT_FOUND(404, "Vital sign not found"),
    VITAL_SIGN_VALUE_INVALID(400, "Value must be positive and at most the type's maximum"),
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
elioo.web.problem-base-uri=https://api.eliooo.org/errors/
```

### Planned starters

| Module | Holds |
|---|---|
| `core-commons` | `ApiResponse`, `ProblemDetail`, `interface ErrorCode`, `AppException`, `ErrorCodes`, `PiiMasker` (plain Java, no auto-configuration) |
| `web-starter` | `IWebFilter`, `ContextPropagationConfig` (reactive only; the servlet stack needs none), `GlobalExceptionHandler`, `core/security` |
| `observability-starter` | `logback-spring.xml`, tracing |
| `db-starter` | R2DBC configuration (reactive; servlet: Spring Data JDBC), `GenericRepository`, `BaseRepositoryCustomImpl`, `DynamicCriteriaBuilder` |

Start with `web-starter`. Until the starters exist, a new project gets the same code as a
`core/` package from `kit/` (§4); when a second service appears, that package moves into
`shared/`.

### Rules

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
