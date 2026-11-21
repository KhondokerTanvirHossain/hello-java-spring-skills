# kit

Files a **new** project copies on day one, so the rules GUIDE.md marks **Enforced (kit)** are
true from the first commit. An existing repo does not get the kit: its own build and `core/`
stay as they are, and the guide applies to the code written in it.

**Status: proven by `scripts/build-sample.sh`.** The script renders this kit (and the
templates) into a sample service and runs `./gradlew build` on it: unit, architecture and
integration tests (Postgres in Testcontainers), coverage, Checkstyle and Spotless. `--kit-only`
builds the kit alone, as a new project on day one. A failure there is a kit bug to fix here.

## What goes where

| Kit file | Copy to | Guide |
|---|---|---|
| `gradle/settings.gradle` | `settings.gradle` | §1 |
| `gradle/build.gradle` | `build.gradle` (root) | §2 |
| `gradle/service.build.gradle` | `services/<service>/build.gradle` (single module: merge into the root build) | §2 |
| `gradle/libs.versions.toml` | `gradle/libs.versions.toml` | §2 |
| `gradle/integration-test-suite.gradle` | `gradle/integration-test-suite.gradle` (applied by the service build) | §2, §11 |
| `gradle/spotless.gradle` | `gradle/spotless.gradle` (applied by the root build) | §12 |
| `gradle/wrapper/gradle-wrapper.properties` | `gradle/wrapper/` (then `gradle wrapper` once, for the jar and scripts) | §2 |
| `config/checkstyle/checkstyle.xml` | `config/checkstyle/checkstyle.xml` | §12 |
| `src/main/resources/*` | the service's `src/main/resources/` | §7, §12 |
| `src/main/java/{{rootPath}}/{{Application}}.java` | the service's root package | §4 |
| `src/main/java/{{rootPath}}/core/**` | the service's `src/main/java/<root path>/core/` | §4, §7, §8, §9 |
| `src/test/java/{{rootPath}}/ArchitectureTest.java` | `src/test/java/<root path>/` | §5 |
| `src/integrationTest/java/{{rootPath}}/integration/*` | `src/integrationTest/java/<root path>/integration/` | §10, §11 |
| `.github/workflows/ci-cd.yml`, `Dockerfile`, `docker-compose.yml` | repo root (the image builds from the repository root) | §6, §12 |

The interim `core/` is the base layer until the shared starters exist (GUIDE §3). When a
second service needs it, the package moves into `shared/` as it is.

## Placeholders

Same as `templates/README.md`, plus:

| Placeholder | Means | Example |
|---|---|---|
| `{{platform}}` | Root project name of a multi-module repo | `elioo-platform` |
| `{{Application}}` | The `@SpringBootApplication` class | `MedsApplication` |

`{{root}}` also appears inside `checkstyle.xml` (the inline fully-qualified type rule, with
dots escaped as `\.`) and `ArchitectureTest.java`.

## Differences from the source repos, on purpose

- `GenericRepository` extends Spring Data's `Repository` marker, not `R2dbcRepository`:
  `findById`/`findAll` skip the soft-delete filter, so they are not in the API.
  `findLiveById` replaces the id lookup.
- `update(id, fields)` resolves every key through the entity mapping and updates live rows
  only; the filter-based mass update is gone (P10).
- `IWebFilter` logs header names, never values (P1). `GlobalExceptionHandler` logs status,
  code and path, never the message or stack (P2, P9); only the last-resort handler for an
  exception nothing caught logs the stack trace.
- No base service, base use case, base controller, base adapter or base port.
- Checkstyle and Spotless keep the source rules; no new checks. A new check is a proposal in
  `decisions.md` (see P14).
