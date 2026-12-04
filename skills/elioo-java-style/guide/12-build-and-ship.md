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

- Two stages. The builder runs the project's own Gradle wrapper on `eclipse-temurin:25-jdk`, so
  the Gradle version lives in one place (`gradle-wrapper.properties`) and no image tag can
  disagree with it.
- Build files are copied and dependencies resolved **before** the source: a source change does
  not download the world again.
- Spring Boot's own layers (`java -Djarmode=tools -jar app.jar extract --layers`):
  dependencies, loader, snapshot dependencies, application, in that order.
- A non-root user, `USER 10001`. It writes no file: logs go to stdout (§7, accepted: P43).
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
FROM eclipse-temurin:25-jdk AS builder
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
FROM eclipse-temurin:25-jre
WORKDIR /app

# A non-root user.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --no-create-home app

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
the IDE; `--profile app` also runs the service's image. The image runs as production does: no
`local` profile, so it logs JSON on stdout (`docker compose logs <service>`), with
`SERVICE_VERSION` and `DEPLOYMENT_ENVIRONMENT` set to `local` and the mock issuer's audience in
`JWT_AUDIENCE`. There is no log volume: the service writes no file (§7, accepted: P43).

```yaml
# GUIDE §6, §12. Local only.
#   docker compose up -d                 Postgres and the mock OAuth2 issuer; run the app from the IDE
#   docker compose --profile app up -d   the same, plus the service's image
# A token for any caller (the subject is the client_id):
#   curl -s -X POST localhost:8090/default/token -d grant_type=client_credentials -d client_id=user-a -d client_secret=any -d role=PATIENT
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
      JWT_AUDIENCE: default
      SERVICE_VERSION: local
      DEPLOYMENT_ENVIRONMENT: local
      DB_R2DBC_URL: r2dbc:postgresql://postgres:5432/health_record
      DB_JDBC_URL: jdbc:postgresql://postgres:5432/health_record
      DB_USERNAME: elioo
      DB_PASSWORD: elioo
      SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUERURI: http://mock-auth:8080/default
    ports:
      - "${APP_PORT:-8080}:8080"
```

On the servlet stack the file is the same without `DB_R2DBC_URL`: the app and Liquibase share one
JDBC `DataSource`, and the pool sizes keep the defaults stated in `application.properties` (§9).
The service's environment is then:

```yaml
    environment:
      JWT_AUDIENCE: default
      SERVICE_VERSION: local
      DEPLOYMENT_ENVIRONMENT: local
      DB_JDBC_URL: jdbc:postgresql://postgres:5432/health_record
      DB_USERNAME: elioo
      DB_PASSWORD: elioo
      SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUERURI: http://mock-auth:8080/default
```

Kit: `kit/reactive/docker-compose.yml`, `kit/servlet/docker-compose.yml`.

Kit check: `scripts/build-sample.sh --up` builds the image, checks it runs as uid 10001, starts
this stack, fetches a token from the mock issuer, creates and lists a record through the API, and
finds the request lines, with the caller's `userId`, in the JSON logs on the container's stdout,
every line carrying `service.name`, `service.version` and `deployment.environment`.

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
        with: { distribution: temurin, java-version: '25' }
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

Kit: `kit/common/.github/workflows/ci-cd.yml`, `kit/common/Dockerfile`.

### Configuration

- `application.properties` holds shared defaults; every secret, URL and credential comes
  from an environment variable (`${DB_PASSWORD}`); nothing secret is committed.
- Profiles: `local`, `dev`, `staging`, `prod` (`application-<profile>.properties`), chosen
  by `SPRING_PROFILES_ACTIVE` and nothing else: **no default profile**. A production start that
  forgot the variable would otherwise load `application-local.properties`, whose mock issuer and
  audience satisfy the security startup check (§6). Local runs set `SPRING_PROFILES_ACTIVE=local`
  in the IDE run configuration; the image in `docker-compose.yml` runs without a profile, set
  by its environment alone, as production is.
- Reactive: R2DBC for the app and JDBC for Liquibase, both from the environment, with every pool
  size set on purpose (§9). Servlet: one JDBC `DataSource` (HikariCP) for the app and Liquibase,
  from the environment, with every pool size set on purpose (§9), and requests on virtual threads.
- Log levels per package from the environment (§7).

```properties
spring.application.name=health-record
spring.r2dbc.url=${DB_R2DBC_URL}
spring.r2dbc.username=${DB_USERNAME}
spring.r2dbc.password=${DB_PASSWORD}
spring.r2dbc.pool.max-size=${DB_POOL_MAX_SIZE:20}
spring.r2dbc.pool.max-acquire-time=${DB_POOL_CONNECTION_TIMEOUT:3000}
spring.liquibase.url=${DB_JDBC_URL}
spring.liquibase.user=${DB_USERNAME}
spring.liquibase.password=${DB_PASSWORD}
spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.yaml
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Servlet:

```properties
spring.application.name=health-record
spring.threads.virtual.enabled=true
spring.datasource.url=${DB_JDBC_URL}
spring.datasource.username=${DB_USERNAME}
spring.datasource.password=${DB_PASSWORD}
spring.datasource.hikari.maximum-pool-size=${DB_POOL_MAX_SIZE:20}
spring.datasource.hikari.connection-timeout=${DB_POOL_CONNECTION_TIMEOUT:3000}
spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.yaml
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Kit: `kit/reactive/src/main/resources/application.properties`,
`kit/servlet/src/main/resources/application.properties`.

### rest.http

Every endpoint gets one hand-run request in `rest.http` at the service root. Locally the token
comes from the mock issuer that `docker compose up` starts (§6):

```http
### Get a token for a local caller (mock-oauth2-server)
# @name token
POST http://localhost:8090/default/token
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials&client_id=user-a&client_secret=any&role=PATIENT

### Record a blood pressure reading
POST http://localhost:8080/api/v2/health-record/patient/vitals
Content-Type: application/json
Authorization: Bearer {{token.response.body.access_token}}
client-request-id: local-{{$uuid}}

{ "type": "BLOOD_PRESSURE", "value": 120, "secondaryValue": 80, "measuredAt": "2026-11-18T08:30:00Z" }
```

### Rules

- **Enforced** Spotless: import order `java`, `javax`, `jakarta`, `org`, `com`, others; no unused imports; no trailing whitespace; final newline; 4-space indent.
- **Enforced** Checkstyle: no `System.out`/`System.err`, no inline fully-qualified project type, lowercase packages, files ≤ 900 lines, methods ≤ 120 lines, ≤ 13 parameters; limits only go down. Only `build/generated/` is excluded.
- **Enforced** [reactive] Checkstyle: no blocking call in main code (`.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()`).
- **Enforced** ArchUnit `ArchitectureTest` runs in every build.
- **Enforced** JaCoCo floor 70% line / 50% branch in `check`, raised over time.
- **Convention** The Sonar quality gate is waited on in CI (`sonar.qualitygate.wait=true`).
- **Convention** The Dockerfile is the fixed one above: wrapper build, cached dependency layer, Boot layers, `USER 10001`, `MaxRAMPercentage=75`, no secrets, no `HEALTHCHECK`. (decided: D14)
- **Convention** `docker-compose.yml` runs Postgres and mock-oauth2-server locally; the service's image under the `app` profile, without the `local` profile, logging JSON on stdout, with no log volume. (decided: D4, accepted: P43)
- **Convention** GitHub Actions runs `./gradlew clean check` on every push; on `main`, Sonar, then the image to GHCR tagged with the SHA; one deploy at a time.
- **Convention** Secrets and URLs come from environment variables; profiles are `local`, `dev`, `staging`, `prod`.
- **Convention** Every endpoint has a request in `rest.http`.
